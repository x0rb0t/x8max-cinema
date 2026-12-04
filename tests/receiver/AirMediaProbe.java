package net.x8max.player;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.KeyEvent;
import android.view.TextureView;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

/** Exercises the Android display and audio path at the JNI media callback boundary. */
public final class AirMediaProbe extends Instrumentation {
  // 12 solid-color frames at 24 fps, encoded by libx264 (baseline, AUD, no B frames, one IDR).
  // The stereo AAC-LC access unit is one silent 1024-sample frame at 44.1 kHz.
  private static final String RED = "AAAAAQkQAAAAAWdCwAraCjbARAAAAwAEAAADAMI8SJqAAAAAAWjOD8gAAAFliIQEv///BFFAAES3xwABH1jgACwhJycn"
      + "JycnJycnXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXgAAAABCTAAAAFBmiAU8HsAAAABCTAAAAFB"
      + "mkAV8HsAAAABCTAAAAFBmmAV8HsAAAABCTAAAAFBmoAW8HsAAAABCTAAAAFBmqAW8HsAAAABCTAAAAFBmsAW8HsAAAAB"
      + "CTAAAAFBmuAW8HsAAAABCTAAAAFBmwAW8HsAAAABCTAAAAFBmyAW8HsAAAABCTAAAAFBm0AW8HsAAAABCTAAAAFBm2AW"
      + "8Hs=";
  private static final String BLUE = "AAAAAQkQAAAAAWdCwAvaDBGwEQAAAwABAAADADCPFCqgAAAAAWjOD8gAAAFliIQEv///BFFAAEknxwABYQjgACGzJycn"
      + "JycnJycnJydddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"
      + "ddeAAAAAAQkwAAABQZogFPAwwAAAAAEJMAAAAUGaQBXwMMAAAAABCTAAAAFBmmAV8DDAAAAAAQkwAAABQZqAFfAwwAAA"
      + "AAEJMAAAAUGaoBXwMMAAAAABCTAAAAFBmsAV8DDAAAAAAQkwAAABQZrgFfAwwAAAAAEJMAAAAUGbABXwMMAAAAABCTAA"
      + "AAFBmyAV8DDAAAAAAQkwAAABQZtAFfAwwAAAAAEJMAAAAUGbYBXwMMA=";
  private static final String BLUE_160 = "AAAAAQkQAAAAAWdCwAraCjbARAAAAwAEAAADAMI8SJqAAAAAAWjOD8gAAAFliIQEv///BFFAAEknxwABYQjgACGzJycn"
      + "JycnJycnXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXgAAAABCTAAAAFBmiAU8HsAAAABCTAAAAFB"
      + "mkAV8HsAAAABCTAAAAFBmmAV8HsAAAABCTAAAAFBmoAW8HsAAAABCTAAAAFBmqAW8HsAAAABCTAAAAFBmsAW8HsAAAAB"
      + "CTAAAAFBmuAW8HsAAAABCTAAAAFBmwAW8HsAAAABCTAAAAFBmyAW8HsAAAABCTAAAAFBm0AW8HsAAAABCTAAAAFBm2AW"
      + "8Hs=";
  private static final String SILENCE = "IRAEYIwc";

  private Cinema cinema;
  private AirReceiver receiver;
  private Method packet, geometry;
  private Field receiverField, textureField, videoField, outputField, trackField, widthField, heightField;
  private final StringBuilder report = new StringBuilder();

  @Override public void onCreate(Bundle args) {
    super.onCreate(args);
    start();
  }
  @Override public void onStart() {
    Bundle result = new Bundle();
    try {
      verify();
      report.append("receiver media probe passed");
      result.putString("stream", report.toString());
      finish(Activity.RESULT_OK, result);
    } catch (Throwable t) {
      result.putString("stream", report + Log.getStackTraceString(t));
      finish(Activity.RESULT_CANCELED, result);
    }
  }
  private static Field field(Class<?> owner, String name) throws Exception {
    Field f = owner.getDeclaredField(name);
    f.setAccessible(true);
    return f;
  }
  private static Method callback(String name, Class<?>... types) throws Exception {
    Method method = AirReceiver.class.getDeclaredMethod(name, types);
    method.setAccessible(true);
    return method;
  }
  private <T> T onUi(Callable<T> action) throws Exception {
    FutureTask<T> task = new FutureTask<>(action);
    runOnMainSync(task);
    return task.get();
  }
  private static void require(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }
  private static void await(String condition, Callable<Boolean> test) throws Exception {
    long limit = SystemClock.elapsedRealtime() + 10000;
    do {
      if (test.call()) return;
      SystemClock.sleep(35);
    } while (SystemClock.elapsedRealtime() < limit);
    throw new AssertionError("Timed out waiting for " + condition);
  }
  private void mark(String message) {
    report.append(message).append('\n');
    Log.i("X8AirMediaProbe", message);
  }
  private static boolean delimiter(byte[] data, int i) {
    return i + 4 < data.length && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0
        && data[i + 3] == 1 && (data[i + 4] & 31) == 9;
  }
  private static byte[][] accessUnits(String fixture) {
    byte[] data = Base64.decode(fixture, Base64.DEFAULT);
    require(delimiter(data, 0), "Missing initial H.264 access unit delimiter");
    byte[][] units = new byte[12][];
    int first = 0, frames = 0;
    for (int i = 1; i <= data.length; i++) {
      if (i < data.length && !delimiter(data, i)) continue;
      units[frames++] = Arrays.copyOfRange(data, first, i);
      first = i;
    }
    require(frames == units.length, "Invalid H.264 fixture");
    return units;
  }
  private void sendGop(String fixture, int width, int height, long baseNs) throws Exception {
    geometry.invoke(receiver, width, height, 0, 0, width, height);
    byte[][] units = accessUnits(fixture);
    for (int i = 0; i < units.length; i++)
      send(0, units[i], baseNs + i * 1_000_000_000L / 24);
  }
  private void send(int type, byte[] au, long timeNs) throws Exception {
    ByteBuffer encoded = ByteBuffer.allocateDirect(au.length);
    encoded.put(au).flip();
    packet.invoke(receiver, type, encoded, timeNs);
  }
  private void mode(String next) throws Exception {
    cinema.command("mode", next, cinema.getResources());
  }
  private boolean rendered(boolean red, int width, int height) throws Exception {
    return onUi(() -> {
      TextureView view = (TextureView) textureField.get(cinema);
      if (view == null || !view.isAvailable() || widthField.getInt(cinema) != width
          || heightField.getInt(cinema) != height) return false;
      Bitmap capture = view.getBitmap(4, 4);
      if (capture == null) return false;
      int pixel = capture.getPixel(2, 2);
      capture.recycle();
      return red ? Color.red(pixel) > 160 && Color.blue(pixel) < 70
                 : Color.blue(pixel) > 160 && Color.red(pixel) < 70;
    });
  }
  private long playedPcm() throws Exception {
    synchronized (receiver) {
      PcmOutput output = (PcmOutput) outputField.get(receiver);
      if (output == null) return 0;
      AudioTrack track = (AudioTrack) trackField.get(output);
      return Integer.toUnsignedLong(track.getPlaybackHeadPosition());
    }
  }
  /** Real-time delivery on a common source clock. The blue segment runs from 1.5 s through 5.5 s. */
  private final class LiveStream {
    final byte[][] red = accessUnits(RED), blue = accessUnits(BLUE_160);
    final byte[] silence = Base64.decode(SILENCE, Base64.DEFAULT);
    final long wall = System.currentTimeMillis() * 1_000_000L, start = System.nanoTime();
    int videoIndex, audioIndex;

    long until(String condition, long limitMs, Callable<Boolean> test) throws Exception {
      while (true) {
        long elapsed = System.nanoTime() - start;
        while (videoIndex * 1_000_000_000L / 24 <= elapsed) {
          byte[][] gop = videoIndex >= 36 && videoIndex < 132 ? blue : red;
          send(0, gop[videoIndex % gop.length], wall + videoIndex * 1_000_000_000L / 24);
          videoIndex++;
        }
        while (audioIndex * 1024L * 1_000_000_000L / 44100 <= elapsed) {
          send(4, silence, wall + audioIndex * 1024L * 1_000_000_000L / 44100);
          audioIndex++;
        }
        if (test.call()) return (System.nanoTime() - start) / 1_000_000L;
        require(elapsed < limitMs * 1_000_000L, "Live stream timed out waiting for " + condition);
        SystemClock.sleep(10);
      }
    }
  }

  private void verifyTimingChanges() throws Exception {
    callback("sessionEnded").invoke(receiver);
    cinema.command("offset", "0", cinema.getResources());
    cinema.command("buffer", "60", cinema.getResources());
    geometry.invoke(receiver, 160, 96, 0, 0, 160, 96);
    long failures = receiver.recoveries;
    LiveStream stream = new LiveStream();
    stream.until("both tracks at the starting preset", 1300,
        () -> playedPcm() > 16000 && rendered(true, 160, 96));
    Object videoBefore, audioBefore, outputBefore;
    Field audioField = field(AirReceiver.class, "audio");
    synchronized (receiver) {
      videoBefore = videoField.get(receiver);
      audioBefore = audioField.get(receiver);
      outputBefore = outputField.get(receiver);
      require(videoBefore != null && audioBefore != null && outputBefore != null, "Missing live outputs");
    }
    sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN);
    await("D-pad to select Balanced", () -> cinema.getSharedPreferences("cinema", 0).getInt("playoutBuffer", -1) == 500);
    sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN);
    await("D-pad to select Smooth", () -> cinema.getSharedPreferences("cinema", 0).getInt("playoutBuffer", -1) == 3000);
    cinema.command("offset", "325", cinema.getResources());
    // The track keeps its original sample counter while the longer buffer fills.
    long[] audioMarker = {-1};
    long blueAt = stream.until("delayed blue frame", 5350, () -> {
      if (audioMarker[0] < 0 && playedPcm() >= 44100 * 3 / 2)
        audioMarker[0] = (System.nanoTime() - stream.start) / 1_000_000L;
      return rendered(false, 160, 96);
    });
    require(audioMarker[0] > 0, "Audio did not reach its 1.5 s marker before the delayed picture");
    long pictureDelay = blueAt - 1500, measuredOffset = blueAt - audioMarker[0];
    require(Math.abs(pictureDelay - 3325) <= 200, "Unexpected long-buffer picture delay: " + pictureDelay);
    require(Math.abs(measuredOffset - 325) <= 180, "Unexpected video vs PCM marker offset: " + measuredOffset);
    mark("3000 ms buffer, +325 ms video: blue delay " + pictureDelay + " ms; PCM marker lead " + measuredOffset + " ms");

    cinema.command("buffer", "60", cinema.getResources());
    long redAt = stream.until("low-latency red frame and restarted audio", 6900,
        () -> rendered(true, 160, 96) && playedPcm() >= 4096);
    long shortDelay = redAt - 5500;
    require(Math.abs(shortDelay - 385) <= 200, "Unexpected short-buffer picture delay: " + shortDelay);
    require(receiver.recoveries == failures, "Timing changes caused codec/output failures");
    synchronized (receiver) {
      require(videoField.get(receiver) == videoBefore, "Changing the preset replaced the live video decoder");
      require(audioField.get(receiver) == audioBefore, "Changing the preset replaced the live AAC decoder");
      require(outputField.get(receiver) == outputBefore, "Changing the preset replaced the live audio output");
    }
    mark("60 ms buffer, +325 ms video: red delay " + shortDelay + " ms; PCM advanced " +
        playedPcm() + " frames, no unexpected codec recovery");
  }
  private void checkEndpoint(Socket session, BufferedReader in, int seq) throws Exception {
    require(onUi(() -> receiver == receiverField.get(cinema)), "Mode switch replaced the receiver");
    String request = "OPTIONS * RTSP/1.0\r\nCSeq: " + seq + "\r\n\r\n";
    session.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
    require("RTSP/1.0 200 OK".equals(in.readLine()), "Persistent RTSP connection was lost");
    boolean matchedSeq = false;
    for (String line; (line = in.readLine()) != null && !line.isEmpty();) {
      if (line.equalsIgnoreCase("CSeq: " + seq)) matchedSeq = true;
    }
    require(matchedSeq, "Wrong RTSP sequence");
  }
  private void verify() throws Exception {
    packet = callback("packet", int.class, ByteBuffer.class, long.class);
    geometry = callback("geometry", int.class, int.class, int.class, int.class, int.class, int.class);
    receiverField = field(Cinema.class, "air");
    textureField = field(Cinema.class, "texture");
    widthField = field(Cinema.class, "sw");
    heightField = field(Cinema.class, "sh");
    videoField = field(AirReceiver.class, "video");
    outputField = field(AirReceiver.class, "output");
    trackField = field(PcmOutput.class, "track");
    cinema = (Cinema) startActivitySync(new Intent(getTargetContext(), Cinema.class)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    try {
      await("receiver on home screen", () -> onUi(() -> receiverField.get(cinema) != null));
      receiver = onUi(() -> (AirReceiver) receiverField.get(cinema));
      receiver.setTiming(0, 400);
      try (Socket session = new Socket(InetAddress.getByName("127.0.0.1"), receiver.listenPort);
           BufferedReader in = new BufferedReader(new InputStreamReader(session.getInputStream(), StandardCharsets.US_ASCII))) {
        session.setSoTimeout(3000);
        checkEndpoint(session, in, 1);
        long origin = System.currentTimeMillis() * 1_000_000L;
        sendGop(RED, 160, 96, origin);
        byte[] silent = Base64.decode(SILENCE, Base64.DEFAULT);
        for (int i = 0; i < 44; i++) send(4, silent, origin + i * 1024L * 1_000_000_000L / 44100);
        require(receiver.videoFrames == 0 && receiver.audioPackets == 44 && playedPcm() == 0,
            "Hidden media was decoded or compressed audio was lost");
        mode("air");
        await("red texture and 160x96 geometry", () -> rendered(true, 160, 96));
        await("decoded AAC reaching the Android mixer", () -> playedPcm() >= 2048);
        mark("Hidden GOP rendered red at 160x96; AudioTrack played " + playedPcm() + " silent PCM frames");
        TextureView old = onUi(() -> (TextureView) textureField.get(cinema));
        mode("home");
        checkEndpoint(session, in, 2);
        synchronized (receiver) {
          require(videoField.get(receiver) == null && outputField.get(receiver) == null,
              "Decoder or audio output survived display detach");
        }
        long before = receiver.videoFrames;
        mode("air");
        await("cached GOP on a new TextureView without new input", () ->
            receiver.videoFrames > before && onUi(() -> textureField.get(cinema) != old) && rendered(true, 160, 96));
        checkEndpoint(session, in, 3);
        mark("Cached GOP rendered on a new TextureView; same RTSP socket answered");
        sendGop(BLUE, 192, 128, System.currentTimeMillis() * 1_000_000L);
        await("blue texture and 192x128 geometry", () -> rendered(false, 192, 128));
        mark("New SPS/PPS and IDR switched the displayed raster to blue at 192x128");
        long failures, frames;
        MediaCodec stopped;
        synchronized (receiver) {
          stopped = (MediaCodec) videoField.get(receiver);
          require(stopped != null, "Missing active decoder");
          frames = receiver.videoFrames;
          failures = receiver.recoveries;
          stopped.stop();
        }
        await("replacement decoder rendering a replayed GOP", () -> {
          synchronized (receiver) {
            if (receiver.recoveries <= failures || receiver.videoFrames <= frames ||
                videoField.get(receiver) == null || videoField.get(receiver) == stopped) return false;
          }
          return rendered(false, 192, 128);
        });
        checkEndpoint(session, in, 4);
        mark("Stopped codec was replaced; cached blue GOP played without a new keyframe");
        verifyTimingChanges();
        checkEndpoint(session, in, 5);
      }
    } finally {
      if (cinema != null) runOnMainSync(cinema::finish);
    }
  }
}
