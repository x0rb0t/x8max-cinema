package net.x8max.player;

import android.media.AudioTrack;
import android.media.MediaFormat;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;

/** Device regression test. Measures when the platform plays the first frame of each silent segment. */
public final class AudioPauseProbe {
  private static final int RATE = 44100, FRAMES = 480, PACKETS = 34, FRAME_BYTES = 4;

  private static long durationUs(long frames) {
    return frames * 1_000_000L / RATE;
  }
  private static Field field(String name) throws Exception {
    Field field = PcmOutput.class.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }
  private static void run(int delay, int gap) throws Exception {
    try (PcmOutput output = new PcmOutput(MediaFormat.createAudioFormat("audio/raw", RATE, 2), delay)) {
      AudioTrack track = (AudioTrack) field("track").get(output);
      Field written = field("written");
      ByteBuffer pcm = ByteBuffer.allocateDirect(FRAMES * FRAME_BYTES);
      long[] marker = {-1, -1}, played = {-1, -1};
      long origin = System.nanoTime() / 1000;
      long second = durationUs(PACKETS * FRAMES) + gap * 1000L;
      int packet = 0, offset = 0;
      while (played[1] < 0 && System.nanoTime() / 1000 - origin < second + (delay + 1800L) * 1000) {
        long now = System.nanoTime() / 1000;
        if (packet < 2 * PACKETS) {
          int segment = packet / PACKETS;
          long pts = origin + segment * second + durationUs((packet % PACKETS) * FRAMES);
          if (pts <= now) {
            pcm.position(offset);
            int accepted = output.write(pcm, pts, offset);
            if (accepted > 0 && packet % PACKETS == 0 && offset == 0)
              marker[segment] = written.getLong(output) - accepted / FRAME_BYTES;
            offset += accepted;
            if (offset == pcm.limit()) {
              packet++;
              offset = 0;
            }
          }
        }
        output.pump();
        long head = Integer.toUnsignedLong(track.getPlaybackHeadPosition());
        for (int i = 0; i < 2; i++) {
          if (played[i] < 0 && marker[i] >= 0 && head > marker[i]
              && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING)
            played[i] = System.nanoTime() / 1000 - durationUs(head - marker[i]);
        }
        Thread.sleep(2);
      }
      if (played[0] < 0 || played[1] < 0)
        throw new AssertionError("Playback head never reached both segments: delay=" + delay + " gap=" + gap);
      long errorMs = (played[1] - played[0] - second) / 1000;
      System.out.println("buffer=" + delay + "ms pause=" + gap + "ms resume drift=" + errorMs + "ms");
      if (Math.abs(errorMs) > 90)
        throw new AssertionError("Unexpected drift after resume");
    }
  }
  public static void main(String[] args) throws Exception {
    run(60, 700);
    run(3000, 250);
    run(3000, 4200);
    run(5000, 850);
    System.exit(0);
  }
}
