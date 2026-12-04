package net.x8max.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.*;
import android.net.nsd.*;
import android.os.Handler;
import android.os.Looper;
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
import java.util.concurrent.locks.LockSupport;
import net.x8max.player.EncodedQueue.Unit;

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
  private Surface surface;
  private final Object packets = new Object();
  private final Handler main = new Handler(Looper.getMainLooper());
  private boolean displaying; // guarded by packets
  private final MirrorFrames mirror = new MirrorFrames();
  private final RecentAudio recentAudio = new RecentAudio();
  private final EncodedQueue pictures = mirror.queue, sounds = recentAudio.queue;
  private static final int[] DEFAULT_SHAPE = {1280, 720, 0, 0, 1280, 720};
  // Shape arrays are immutable snapshots shared by all packets in the same display configuration.
  private int[] incomingShape = DEFAULT_SHAPE, decoderShape;
  private static final class ShapeChange {
    final long pts;
    final int[] shape;
    ShapeChange(long pts, int[] shape) {
      this.pts = pts;
      this.shape = shape;
    }
  }
  private final ArrayDeque<ShapeChange> shapeChanges = new ArrayDeque<>();
  final int listenPort;
  private long videoRetry, audioRetry;
  volatile long droppedVideo, recoveries;
  private int pendingVideo = -1;
  private long pendingVideoPts;
  private final NsdManager nsd;
  private final ArrayList<Publication> publications = new ArrayList<>();
  private long handle;
  private volatile boolean live = true;
  private volatile Thread pump;
  private volatile long lastPacketNs;
  private MediaCodec video, audio;
  private PcmOutput output;
  private final SharedPreferences prefs;
  private final PlaybackVolume volume;
  final MacTransport remote;
  private final MediaCodec.BufferInfo vi = new MediaCodec.BufferInfo(), ai = new MediaCodec.BufferInfo();
  private int audioType = -1, pendingAudio = -1, pendingOffset;
  private boolean waitForKey = true;
  private String lastVideoError = "", lastAudioError = "";
  private long lastVideoInputPts, videoRecoveryThrough = Long.MIN_VALUE;
  private static final class Timing {
    final int videoMs, audioMs;
    Timing(int offset, int buffer) {
      videoMs = buffer + Math.max(0, offset);
      audioMs = buffer + Math.max(0, -offset);
    }
  }
  private volatile Timing requestedTiming;
  private Timing timing;
  private static final byte[] AAC_ELD = {(byte) 0xf8, (byte) 0xe8, 0x50, 0}, AAC_LC = {0x12, 0x10};
  private boolean resendAudioConfig;
  private byte[] decoderSps, decoderPps;

  volatile int underruns;
  volatile long audioPackets, videoFrames, missedInputs;
  private volatile boolean gotVideo;
  private long clockShiftNs = Long.MIN_VALUE;
  private long presentationTime(long pts) {
    long now = System.nanoTime(), due = now + (pts - System.currentTimeMillis() * 1_000_000L);
    if (pts <= 0 || Math.abs(due - now) > 5_000_000_000L)
      return now;
    if (clockShiftNs == Long.MIN_VALUE)
      clockShiftNs = now - due;
    return due + clockShiftNs;
  }

  AirReceiver(Context c, Events events, int offset, int buffer, PlaybackVolume volume) {
    this.events = events;

    timing = requestedTiming = new Timing(offset, buffer);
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
    listenPort = port(handle);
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
    s.setPort(listenPort);
    byte[] data = txt(handle, air);
    for (int i = 0; i < data.length;) {
      int n = data[i++] & 255;
      String v = new String(data, i, n, StandardCharsets.US_ASCII);
      i += n;
      int eq = v.indexOf('=');
      s.setAttribute(v.substring(0, eq), v.substring(eq + 1));
    }
    Publication pub = new Publication(s, air);
    publications.add(pub);
    pub.register();
  }
  private final class Publication implements NsdManager.RegistrationListener {
    final NsdServiceInfo info;
    final boolean airplay;
    private boolean registered;
    private int backoff = 1000;
    private final Runnable retry = this::register;
    Publication(NsdServiceInfo info, boolean airplay) {
      this.info = info;
      this.airplay = airplay;
    }
    void register() {
      if (!live || registered)
        return;
      try {
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, this);
        registered = true;
      } catch (RuntimeException e) {
        Log.w("X8Bonjour", "Register", e);
        failed(NsdManager.FAILURE_INTERNAL_ERROR);
      }
    }
    void failed(int reason) {
      registered = false;
      if (!live)
        return;
      Log.w("X8Bonjour", info.getServiceType() + " registration failed: " + reason);
      events.notice(R.string.bonjour_error, reason);
      main.removeCallbacks(retry);
      main.postDelayed(retry, backoff);
      backoff = Math.min(30000, backoff * 2);
    }
    void cancel() {
      main.removeCallbacks(retry);
      if (registered)
        try {
          nsd.unregisterService(this);
        } catch (RuntimeException ignored) {
        }
    }
    public void onServiceRegistered(NsdServiceInfo actual) {
      main.post(() -> {
        if (!live)
          return;
        backoff = 1000;
        if (airplay && !gotVideo)
          events.notice(R.string.air_service, actual.getServiceName());
      });
    }
    public void onRegistrationFailed(NsdServiceInfo info, int code) {
      main.post(() -> failed(code));
    }
    public void onServiceUnregistered(NsdServiceInfo info) {}
    public void onUnregistrationFailed(NsdServiceInfo info, int code) {
      Log.w("X8Bonjour", "Unregister: " + code);
    }
  }
  private void geometry(int sw, int sh, int x, int y, int w, int h) {
    synchronized (packets) {
      if (!live)
        return;
      int[] old = incomingShape;
      if (old[0] == sw && old[1] == sh && old[2] == x && old[3] == y && old[4] == w && old[5] == h)
        return;
      if (old[0] != sw || old[1] != sh)
        mirror.resetHistory();
      incomingShape = new int[] {sw, sh, x, y, w, h};
    }
  }
  synchronized void setSurface(Surface next) {
    if (surface == next || !live)
      return;
    surface = next;
    timing = requestedTiming;
    synchronized (packets) {
      displaying = next != null;
      restartAtKey = false;
      if (displaying) {
        replayMedia();
      } else {
        sounds.clear();
        pictures.clear();
      }
    }
    releaseVideo();
    releaseAudio();
    videoRetry = audioRetry = 0;
    gotVideo = false;
    lastVideoError = lastAudioError = "";
    videoRecoveryThrough = Long.MIN_VALUE;
    LockSupport.unpark(pump);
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
  private int videoDelay() {
    return timing.videoMs;
  }
  private int audioDelay() {
    return timing.audioMs;
  }

  // Called with the packets lock held. If only a newer keyframe survived, start audio there too.
  private void replayMedia() {
    long now = System.nanoTime();
    long videoCutoff = now - videoDelay() * 1_000_000L;
    long audioCutoff = now - audioDelay() * 1_000_000L;
    long firstVideo = mirror.replay(videoCutoff);
    if (firstVideo > videoCutoff)
      audioCutoff = Math.max(audioCutoff, firstVideo);
    recentAudio.replayFrom(audioCutoff);
  }

  void setTiming(int offset, int buffer) {
    requestedTiming = new Timing(offset, buffer);
    LockSupport.unpark(pump);
  }

  private void applyTiming(Timing next) {
    int previous = timing.audioMs;
    if (next.videoMs < timing.videoMs && decoderSps != null) {
      synchronized (packets) {
        mirror.skipToKey(System.nanoTime() - next.videoMs * 1_000_000L, decoderSps, decoderPps);
      }
    }
    timing = next;
    if (previous == next.audioMs)
      return;
    if (next.audioMs < previous) {
      // A shorter delay moves the audio read position forward. Flush queued AAC/PCM on the
      // output thread and feed the same decoder from the new position. No Surface is touched.
      if (audio != null) {
        audio.flush();
        resendAudioConfig = output == null;
        pendingAudio = -1;
        pendingOffset = 0;
      }
      synchronized (packets) {
        recentAudio.replayFrom(System.nanoTime() - next.audioMs * 1_000_000L);
      }
    }
    if (output != null)
      output.setDelay(next.audioMs);
  }
  private void packet(int type, ByteBuffer bytes, long ptsNs) {
    if (!live || !bytes.hasRemaining() || bytes.remaining() > (type == 0 ? 4 << 20 : 2 << 20))
      return;
    if (type != 0 && type != 4 && type != 8) {
      error(R.string.audio_type_error, type);
      return;
    }
    // The RTP threads never wait for MediaCodec or AudioTrack I/O.
    synchronized (packets) {
      if (!live)
        return;
      EncodedQueue q = type == 0 ? pictures : sounds;
      Unit p = q.copy(type, bytes, presentationTime(ptsNs));
      if (type == 0) {
        p.shape = incomingShape;
        mirror.remember(p);
        if (displaying && !restartAtKey && !mirror.enqueueLive(p)) {
          missedInputs += q.ready.size();
          q.clear();
          // Rebuild on the codec thread after its in-flight input has been released.
          restartAtKey = true;
        }
      } else {
        recentAudio.remember(p);
        if (displaying) {
          while (!q.fits(p) && !q.ready.isEmpty()) {
            q.remove();
            missedInputs++;
          }
          q.add(p);
        }
      }
      q.release(p);
      if (type != 0)
        audioPackets++;
      if (displaying) {
        lastPacketNs = System.nanoTime();
        LockSupport.unpark(pump);
      }
    }
  }
  private boolean restartAtKey; // guarded by packets
  private void feed(EncodedQueue q, boolean isVideo) throws java.io.IOException {
    for (int i = 0; i < 12; i++) {
      Unit p;
      boolean reset = false;
      synchronized (packets) {
        if (isVideo && restartAtKey) {
          mirror.replay(System.nanoTime() - videoDelay() * 1_000_000L);
          reset = true;
          restartAtKey = false;
        }
        p = q.ready.peek();
        if (p != null)
          p.owners++; // The producer can evict p while the codec is running.
      }
      if (reset)
        releaseVideo();
      if (p == null)
        return;
      boolean consume = false;
      try {
        if (isVideo && video != null && decoderShape != null
            && (decoderShape[0] != p.shape[0] || decoderShape[1] != p.shape[1])) {
          // A new raster takes effect on its presentation timeline, after buffered old frames play.
          if (p.pts + videoDelay() * 1_000_000L > System.nanoTime() + 40_000_000L)
            return;
          releaseVideo();
        }
        if (isVideo && waitForKey && p.sps == null) {
          consume = true;
          continue;
        }
        if (isVideo && p.pts + videoDelay() * 1_000_000L - System.nanoTime() > 150_000_000L)
          return;
        if (isVideo)
          lastVideoInputPts = p.pts / 1000L * 1000L;
        if (isVideo && video == null) {
          MediaFormat f = MediaFormat.createVideoFormat("video/avc", p.shape[0], p.shape[1]);
          f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 << 20);
          f.setByteBuffer("csd-0", ByteBuffer.wrap(p.sps));
          f.setByteBuffer("csd-1", ByteBuffer.wrap(p.pps));
          video = MediaCodec.createDecoderByType("video/avc");
          video.configure(f, surface, null, 0);
          video.start();
        } else if (!isVideo && (audio == null || audioType != p.type)) {
          releaseAudio();
          MediaFormat f = MediaFormat.createAudioFormat("audio/mp4a-latm", 44100, 2);
          f.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
          f.setByteBuffer("csd-0", ByteBuffer.wrap(p.type == 8 ? AAC_ELD : AAC_LC));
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
        // An early flush can precede the first output-format event and discard the initial CSD.
        if (!isVideo && resendAudioConfig) {
          byte[] config = audioType == 8 ? AAC_ELD : AAC_LC;
          in.put(config);
          c.queueInputBuffer(idx, 0, config.length, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
          resendAudioConfig = false;
          continue;
        }
        in.put(p.data, 0, p.size);
        c.queueInputBuffer(idx, 0, p.size, p.pts / 1000L, 0);
        consume = true;
        if (isVideo) {
          if (decoderShape != p.shape)
            shapeChanges.add(new ShapeChange(p.pts / 1000L * 1000L, p.shape));
          decoderShape = p.shape;
          if (p.sps != null) {
            decoderSps = p.sps;
            decoderPps = p.pps;
          }
          waitForKey = false;
        }
      } catch (RuntimeException | java.io.IOException e) {
        consume = true;
        throw e;
      } finally {
        synchronized (packets) {
          if (consume && q.ready.peek() == p)
            q.remove();
          q.release(p);
        }
      }
    }
  }
  private synchronized void error(int id, Object detail) {
    boolean picture = id == R.string.decoder_error;
    String msg = id + " " + detail;
    if (msg.equals(picture ? lastVideoError : lastAudioError))
      return;
    if (picture)
      lastVideoError = msg;
    else
      lastAudioError = msg;
    Log.w("X8Media", msg);
    if (surface != null && live)
      events.notice(id, detail);
  }
  private void drain() {
    Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
    while (live) {
      long sleepNs = Long.MAX_VALUE;
      synchronized (this) {
        if (live && surface != null) {
          long now = System.nanoTime();
          Timing next = requestedTiming;
          if (next != timing) {
            try {
              applyTiming(next);
            } catch (RuntimeException e) {
              recoveries++;
              releaseAudio();
              error(R.string.output_error, e.toString());
            }
          }
          if (now >= videoRetry) {
            videoRetry = 0;
            try {
              feed(pictures, true);
              drainVideo();
            } catch (RuntimeException | java.io.IOException e) {
              recoveries++;
              releaseVideo();
              synchronized (packets) {
                if (videoRecoveryThrough == Long.MIN_VALUE)
                  mirror.replay(System.nanoTime() - videoDelay() * 1_000_000L);
                else
                  mirror.discardUntilKeyframe();
                videoRecoveryThrough = Math.max(videoRecoveryThrough, lastVideoInputPts);
              }
              videoRetry = now + 500_000_000L;
              error(R.string.decoder_error, e.toString());
            }
          }
          if (now >= audioRetry) {
            audioRetry = 0;
            try {
              feed(sounds, false);
              drainAudio();
            } catch (RuntimeException | java.io.IOException e) {
              recoveries++;
              releaseAudio();
              audioRetry = now + 200_000_000L;
              error(R.string.output_error, e.toString());
            }
          }
          if (video != null || audio != null || videoRetry > 0 || audioRetry > 0) {
            long quietNs = now - lastPacketNs;
            sleepNs = quietNs > (Math.max(audioDelay(), videoDelay()) + 500L) * 1_000_000L ? 40_000_000L
                                                                                           : 4_000_000L;
          } else {
            synchronized (packets) {
              if (!pictures.ready.isEmpty() || !sounds.ready.isEmpty())
                sleepNs = 4_000_000L;
            }
          }
        }
      }
      if (sleepNs == Long.MAX_VALUE)
        LockSupport.park(this);
      else
        LockSupport.parkNanos(this, sleepNs);
    }
  }
  private void drainVideo() {
    if (video == null)
      return;
    int late = -1;
    long latePts = 0;
    try {
      for (int i = 0; i < 12; i++) {
        if (pendingVideo < 0) {
          int n = video.dequeueOutputBuffer(vi, 0);
          if (n == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED)
            continue;
          if (n < 0)
            break;
          pendingVideo = n;
          pendingVideoPts = vi.presentationTimeUs * 1000L;
        }
        long now = System.nanoTime(), due = pendingVideoPts + videoDelay() * 1_000_000L;
        if (due > now + 40_000_000L)
          break;
        int n = pendingVideo;
        pendingVideo = -1;
        if (late >= 0) {
          video.releaseOutputBuffer(late, false);
          droppedVideo++;
          late = -1;
        }
        if (due < now - 50_000_000L) {
          late = n;
          latePts = pendingVideoPts;
          continue;
        }
        video.releaseOutputBuffer(n, Math.max(now, due));
        frameRendered(pendingVideoPts);
      }
    } finally {
      // Preserve the last frame of a still/paused screen. Discard only superseded, already late output.
      if (late >= 0) {
        video.releaseOutputBuffer(late, true);
        frameRendered(latePts);
      }
    }
  }
  private void frameRendered(long pts) {
    videoFrames++;
    int[] shape = null;
    while (!shapeChanges.isEmpty() && shapeChanges.element().pts <= pts) shape = shapeChanges.remove().shape;
    if (shape != null)
      events.shape(shape[0], shape[1], shape[2], shape[3], shape[4], shape[5]);
    // Replayed good frames before a damaged packet do not establish recovery.
    if (pts > videoRecoveryThrough)
      videoRecoveryThrough = Long.MIN_VALUE;
    if (!gotVideo || !lastVideoError.isEmpty()) {
      gotVideo = true;
      lastVideoError = "";
      if (lastAudioError.isEmpty())
        events.notice(0);
    }
  }
  private void drainAudio() {
    if (audio == null)
      return;
    for (int i = 0; i < 12; i++) {
      if (pendingAudio < 0) {
        int n = audio.dequeueOutputBuffer(ai, 0);
        if (n == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || (n >= 0 && output == null)) {
          MediaFormat format = audio.getOutputFormat();
          if (output == null || !output.matches(format)) {
            if (output != null) {
              volume.attach(null);
              output.close();
            }
            output = new PcmOutput(format, audioDelay());
            volume.attach(output::setGain);
          }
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
      if (!lastAudioError.isEmpty()) {
        lastAudioError = "";
        if (gotVideo && lastVideoError.isEmpty())
          events.notice(0);
      }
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
  private void releaseVideo() {
    releaseCodec(video);
    video = null;
    pendingVideo = -1;
    decoderShape = null;
    decoderSps = decoderPps = null;
    shapeChanges.clear();
    waitForKey = true;
  }
  private void releaseAudio() {
    releaseCodec(audio);
    audio = null;
    resendAudioConfig = false;
    pendingAudio = -1;
    if (output != null) {
      volume.attach(null);
      output.close();
      output = null;
    }
  }
  private synchronized void flushAudio() {
    synchronized (packets) {
      recentAudio.reset();
    }
    releaseAudio();
  }
  private synchronized void sessionEnded() {
    synchronized (packets) {
      mirror.reset();
      recentAudio.reset();
      incomingShape = DEFAULT_SHAPE;
      restartAtKey = false;
      clockShiftNs = Long.MIN_VALUE;
    }
    releaseVideo();
    releaseAudio();
    videoRetry = audioRetry = 0;
    lastVideoError = lastAudioError = "";
    videoRecoveryThrough = Long.MIN_VALUE;
    gotVideo = false;
    if (live && surface != null)
      events.notice(R.string.air_wait);
  }
  @Override
  public void close() {
    if (!live)
      return;
    live = false;
    main.removeCallbacksAndMessages(null);
    remote.close();
    for (Publication pub : publications) pub.cancel();
    publications.clear();
    if (pump != null)
      pump.interrupt();
    sessionEnded();
    // Upstream joins RTSP/RTP threads and may wait for a network timeout. Never join them on the UI.
    final long retiring = handle;
    handle = 0;
    if (retiring != 0)
      new Thread(() -> closeNative(retiring), "X8-stop-receiver").start();
  }
}
