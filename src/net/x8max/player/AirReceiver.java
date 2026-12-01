package net.x8max.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.*;
import android.net.nsd.*;
import android.os.Process;
import android.util.Log;
import android.view.Surface;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Locale;
import java.util.UUID;

/** Native transport owns compressed packet memory only for the duration of packet(). */
final class AirReceiver implements AutoCloseable {
  interface Events {
    void shape(int width, int height, int x, int y, int activeWidth, int activeHeight);
    void notice(int id, Object... args);
    void transportChanged();
    void transportNotice(int id);
  }
  static {
    System.loadLibrary("receiver");
  }
  private native long open(byte[] id, String keyFile);
  private native int port(long h);
  private native byte[] txt(long h, boolean air);
  private native void closeNative(long h);
  private final Events events;
  private final Surface surface;
  private final NsdManager nsd;
  private final ArrayList<NsdManager.RegistrationListener> publications = new ArrayList<>();
  private long handle;
  private volatile boolean live = true;
  private Thread pump;
  private MediaCodec video, audio;
  private PcmOutput output;
  private final SharedPreferences prefs;
  private final PlaybackVolume volume;
  final MacTransport remote;
  private final MediaCodec.BufferInfo vi = new MediaCodec.BufferInfo(), ai = new MediaCodec.BufferInfo();
  private int width = 1280, height = 720, audioType = -1, pendingAudio = -1, pendingOffset;
  private boolean waitForKey = true;
  private String lastError = "";
  private int offsetMs, bufferMs;
  private boolean catchingUpVideo;
  volatile int underruns;
  volatile long audioPackets, videoFrames, missedInputs;
  private boolean gotVideo;
  private long clockShiftNs = Long.MIN_VALUE;
  private long presentationTime(long pts) {
    long now = System.nanoTime(), due = pts + wallToMono;
    if (pts <= 0 || Math.abs(due - now) > 5_000_000_000L)
      return now;
    if (clockShiftNs == Long.MIN_VALUE)
      clockShiftNs = now - due;
    return due + clockShiftNs;
  }
  private final long wallToMono = System.nanoTime() - System.currentTimeMillis() * 1000000L;
  AirReceiver(Context c, Surface s, Events events, int offset, int buffer, PlaybackVolume volume) {
    this.events = events;
    surface = s;
    offsetMs = offset;
    bufferMs = buffer;
    nsd = (NsdManager) c.getSystemService(Context.NSD_SERVICE);
    prefs = c.getSharedPreferences("receiver", 0);
    this.volume = volume;
    remote = new MacTransport(nsd, events);
    String id = prefs.getString("id", null);
    if (id == null) {
      id = "02" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase(Locale.ROOT);
      prefs.edit().putString("id", id).apply();
    }
    byte[] raw = new byte[6];
    for (int i = 0; i < 6; i++) raw[i] = (byte) Integer.parseInt(id.substring(i * 2, i * 2 + 2), 16);
    handle = open(raw, new File(c.getFilesDir(), "pairing.pem").getPath());
    if (handle == 0)
      throw new IllegalStateException(c.getString(R.string.receiver_error));
    try {
      advertise("X8Max Cinema", "_airplay._tcp.", true);
      advertise(id + "@X8Max Cinema", "_raop._tcp.", false);
      pump = new Thread(this::drain, "X8-codec-output");
      pump.start();
    } catch (RuntimeException e) {
      close();
      throw e;
    }
  }
  private void advertise(String name, String type, boolean air) {
    NsdServiceInfo s = new NsdServiceInfo();
    s.setServiceName(name);
    s.setServiceType(type);
    s.setPort(port(handle));
    byte[] data = txt(handle, air);
    for (int i = 0; i < data.length;) {
      int n = data[i++] & 255;
      String v = new String(data, i, n, StandardCharsets.US_ASCII);
      i += n;
      int eq = v.indexOf('=');
      s.setAttribute(v.substring(0, eq), v.substring(eq + 1));
    }
    NsdManager.RegistrationListener l = new NsdManager.RegistrationListener() {
      public void onServiceRegistered(NsdServiceInfo info) {
        if (air && live)
          events.notice(R.string.air_service, info.getServiceName());
      }
      public void onRegistrationFailed(NsdServiceInfo info, int code) {
        if (live)
          events.notice(R.string.bonjour_error, code);
      }
      public void onServiceUnregistered(NsdServiceInfo info) {}
      public void onUnregistrationFailed(NsdServiceInfo info, int code) {}
    };
    nsd.registerService(s, NsdManager.PROTOCOL_DNS_SD, l);
    publications.add(l);
  }
  private synchronized void geometry(int sw, int sh, int x, int y, int w, int h) {
    if (!live)
      return;
    // The encoded raster and active rectangle can differ when a Mac enters fullscreen.
    // Keep decoder dimensions and display adjustment independent.
    if (width != sw || height != sh) {
      pictures.clear();
      releaseCodec(video);
      video = null;
      waitForKey = true;
    }
    width = sw;
    height = sh;
    events.shape(sw, sh, x, y, w, h);
    Log.i("X8Geometry", sw + "x" + sh + " active=" + w + "x" + h + " at " + x + "," + y);
  }
  private float getVolumeDb() {
    return volume.db();
  }
  private synchronized void setVolumeDb(float db) {
    if (live)
      volume.setDb(db);
  }
  private void offerRemote(long tag, byte[] peer, int scope, String id, String key) {
    remote.offer(tag, peer, scope, id, key);
  }
  private void endRemote(long tag) {
    remote.end(tag);
  }
  private static boolean startsSequence(ByteBuffer b) {
    for (int i = 0; i + 4 < b.limit(); i++) {
      int p = -1;
      if (b.get(i) == 0 && b.get(i + 1) == 0) {
        if (b.get(i + 2) == 1)
          p = i + 3;
        else if (b.get(i + 2) == 0 && b.get(i + 3) == 1)
          p = i + 4;
      }
      if (p >= 0 && ((b.get(p) & 31) == 7 || (b.get(p) & 31) == 5))
        return true;
    }
    return false;
  }
  private static final class Unit {
    byte[] data = new byte[0];
    int size, type;
    long pts;
  }
  // Keep the jitter buffer compressed. Audio and video have separate budgets so large keyframes
  // cannot evict sound. The limits cover 5 s plus A/V correction at 720p30 and 44.1 kHz AAC-ELD.
  private static final class PacketQueue {
    final ArrayDeque<Unit> ready = new ArrayDeque<>(), spare = new ArrayDeque<>();
    final int maxPackets, maxBytes;
    int allocated;
    PacketQueue(int maxPackets, int maxBytes) {
      this.maxPackets = maxPackets;
      this.maxBytes = maxBytes;
    }
    boolean fits(int size) {
      int capacity = spare.isEmpty() ? size : Math.max(spare.element().data.length, size);
      return ready.size() < maxPackets && allocated + capacity <= maxBytes;
    }
    void add(int type, ByteBuffer bytes, long pts) {
      Unit p = spare.poll();
      if (p == null)
        p = new Unit();
      p.size = bytes.remaining();
      if (p.data.length < p.size)
        p.data = new byte[p.size];
      bytes.get(p.data, 0, p.size);
      p.pts = pts;
      p.type = type;
      allocated += p.data.length;
      ready.add(p);
    }
    void remove() {
      Unit p = ready.remove();
      allocated -= p.data.length;
      if (spare.size() < 12 && p.data.length <= 262144)
        spare.add(p);
    }
    void clear() {
      ready.clear();
      spare.clear();
      allocated = 0;
    }
  }
  private final PacketQueue pictures = new PacketQueue(320, 24 << 20),
                            sounds = new PacketQueue(1024, 2 << 20);
  private int videoDelay() {
    return bufferMs + Math.max(0, offsetMs);
  }
  private int audioDelay() {
    return bufferMs + Math.max(0, -offsetMs);
  }

  synchronized void setTiming(int offset, int buffer) {
    int oldVideo = videoDelay(), oldAudio = audioDelay();
    offsetMs = offset;
    bufferMs = buffer;
    if (videoDelay() < oldVideo)
      catchingUpVideo = true;
    if (audioDelay() != oldAudio) {
      // Discard PCM queued at the previous delay. Fresh AAC packets need no keyframe.
      releaseAudio();
      long cutoff = System.nanoTime() - audioDelay() * 1_000_000L;
      while (!sounds.ready.isEmpty() && sounds.ready.element().pts < cutoff) sounds.remove();
    }
  }
  private synchronized void packet(int type, ByteBuffer bytes, long ptsNs) {
    if (!live || bytes.remaining() == 0)
      return;
    if (type != 0 && type != 4 && type != 8) {
      error(R.string.audio_type_error, type);
      return;
    }
    PacketQueue q = type == 0 ? pictures : sounds;
    int n = bytes.remaining();
    if (n > 4 * 1024 * 1024)
      return;
    if (!q.fits(n)) {
      missedInputs += q.ready.size();
      q.clear();
      if (type == 0)
        waitForKey = true;
    }
    if (type == 0 && waitForKey) {
      if (!startsSequence(bytes))
        return;
      waitForKey = false;
    }
    q.add(type, bytes, presentationTime(ptsNs));
    if (type != 0)
      audioPackets++;
  }
  private void feed(PacketQueue q, boolean isVideo) {
    for (int i = 0; i < 8 && !q.ready.isEmpty(); i++) {
      Unit p = q.ready.element();
      // AudioTrack supplies backpressure and clocks continuous PCM after the initial pre-roll.
      // Re-scheduling each AAC packet against NTP can starve the mixer on a clock correction.
      if (isVideo && p.pts + videoDelay() * 1_000_000L - System.nanoTime() > 45_000_000L)
        return;
      try {
        if (isVideo && video == null) {
          MediaFormat f =
              MediaFormat.createVideoFormat("video/avc", Math.min(width, 1920), Math.min(height, 1080));
          f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 << 20);
          video = MediaCodec.createDecoderByType("video/avc");
          video.configure(f, surface, null, 0);
          video.start();
        } else if (!isVideo && (audio == null || audioType != p.type)) {
          releaseAudio();
          MediaFormat f = MediaFormat.createAudioFormat("audio/mp4a-latm", 44100, 2);
          f.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
          f.setByteBuffer("csd-0",
              ByteBuffer.wrap(
                  p.type == 8 ? new byte[] {(byte) 0xf8, (byte) 0xe8, 0x50, 0} : new byte[] {0x12, 0x10}));
          audio = MediaCodec.createDecoderByType("audio/mp4a-latm");
          audio.configure(f, null, null, 0);
          audio.start();
          audioType = p.type;
        }
        MediaCodec c = isVideo ? video : audio;
        int idx = c.dequeueInputBuffer(0);
        if (idx < 0)
          return;
        ByteBuffer in = c.getInputBuffer(idx);
        in.clear();
        in.put(p.data, 0, p.size);
        c.queueInputBuffer(idx, 0, p.size, p.pts / 1000L, 0);
        q.remove();
      } catch (RuntimeException | java.io.IOException e) {
        if (isVideo) {
          releaseCodec(video);
          video = null;
          waitForKey = true;
        } else
          releaseAudio();
        q.clear();
        error(R.string.decoder_error, e.toString());
        return;
      }
    }
  }
  private void error(int id, Object detail) {
    String msg = id + " " + detail;
    if (!msg.equals(lastError)) {
      lastError = msg;
      Log.w("X8Media", msg);
      events.notice(id, detail);
    }
  }
  private void drain() {
    Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
    while (live) {
      synchronized (this) {
        try {
          drainReady();
        } catch (RuntimeException e) {
          error(R.string.output_error, e.toString());
        }
      }
      try {
        Thread.sleep(3);
      } catch (InterruptedException e) {
        break;
      }
    }
  }
  private void drainReady() {
    feed(sounds, false);
    feed(pictures, true);
    if (video != null) {
      for (int i = 0; i < 8; i++) {
        int n = video.dequeueOutputBuffer(vi, 0);
        if (n == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          Log.i("X8Geometry", "output " + video.getOutputFormat());
          continue;
        }
        if (n < 0)
          break;
        long due = vi.presentationTimeUs * 1000L + videoDelay() * 1_000_000L;
        if (catchingUpVideo && due < System.nanoTime() - 50_000_000L) {
          video.releaseOutputBuffer(n, false);
          continue;
        }
        catchingUpVideo = false;
        video.releaseOutputBuffer(n, Math.max(System.nanoTime(), due));
        videoFrames++;
        if (!gotVideo) {
          gotVideo = true;
          events.notice(0);
        }
      }
    }
    if (audio == null)
      return;
    for (int i = 0; i < 12; i++) {
      if (pendingAudio < 0) {
        int n = audio.dequeueOutputBuffer(ai, 0);
        if (n == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || (n >= 0 && output == null)) {
          if (output != null) {
            volume.attach(null);
            output.close();
          }
          output = new PcmOutput(audio.getOutputFormat(), audioDelay());
          volume.attach(output::setGain);
        }
        if (n == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED)
          continue;
        if (n < 0)
          break;
        pendingAudio = n;
        pendingOffset = 0;
      }
      ByteBuffer b = audio.getOutputBuffer(pendingAudio);
      b.limit(ai.offset + ai.size);
      b.position(ai.offset + pendingOffset);
      pendingOffset += output.write(b, ai.presentationTimeUs, pendingOffset);
      if (pendingOffset < ai.size)
        break;
      audio.releaseOutputBuffer(pendingAudio, false);
      pendingAudio = -1;
    }
    if (output != null) {
      output.pump();
      underruns = output.underruns();
    }
  }
  private static void releaseCodec(MediaCodec c) {
    if (c != null) {
      try {
        c.release();
      } catch (RuntimeException ignored) {
      }
    }
  }
  private void releaseAudio() {
    releaseCodec(audio);
    audio = null;
    pendingAudio = -1;
    if (output != null) {
      volume.attach(null);
      output.close();
      output = null;
    }
  }
  private synchronized void flushAudio() {
    sounds.clear();
    releaseAudio();
  }
  private synchronized void sessionEnded() {
    pictures.clear();
    sounds.clear();
    catchingUpVideo = false;
    releaseCodec(video);
    video = null;
    releaseAudio();
    waitForKey = true;
    gotVideo = false;
    clockShiftNs = Long.MIN_VALUE;
    if (live)
      events.notice(R.string.air_wait);
  }
  @Override
  public void close() {
    live = false;
    remote.close();
    for (NsdManager.RegistrationListener l : publications) try {
        nsd.unregisterService(l);
      } catch (RuntimeException ignored) {
      }
    publications.clear();
    if (handle != 0) {
      closeNative(handle);
      handle = 0;
    }
    if (pump != null) {
      pump.interrupt();
      try {
        pump.join(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    sessionEnded();
  }
}
