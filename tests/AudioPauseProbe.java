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
  private static void checkTiming(String phase, long playedUs, long expectedUs) {
    long errorMs = (playedUs - expectedUs) / 1000;
    System.out.println(phase + " error=" + errorMs + "ms");
    if (playedUs < 0 || Math.abs(errorMs) > 120)
      throw new AssertionError(phase + " missed playback time by " + errorMs + " ms");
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
      checkTiming("Startup buffer=" + delay, played[0], origin + delay * 1000L);
      checkTiming("Resume buffer=" + delay + " gap=" + gap, played[1], origin + second + delay * 1000L);
      long errorMs = (played[1] - played[0] - second) / 1000;
      System.out.println("buffer=" + delay + "ms pause=" + gap + "ms resume drift=" + errorMs + "ms");
      if (Math.abs(errorMs) > 90)
        throw new AssertionError("Unexpected drift after resume");
    }
  }
  private enum Delivery { BURST, BURST_WITH_LOSS, CONSTANT_DELAY }
  private static void runLateDelivery(Delivery delivery) throws Exception {
    int delay = 60, stallPacket = 35, markerPacket = 155;
    long stallUs = 450_000;
    try (PcmOutput output = new PcmOutput(MediaFormat.createAudioFormat("audio/raw", RATE, 2), delay)) {
      AudioTrack track = (AudioTrack) field("track").get(output);
      Field written = field("written");
      ByteBuffer pcm = ByteBuffer.allocateDirect(FRAMES * FRAME_BYTES);
      long origin = System.nanoTime() / 1000;
      long resumeAt = origin + durationUs(stallPacket * FRAMES) + stallUs;
      long marker = -1, played = -1, beforeStall = 0;
      int packet = 0, offset = 0;
      while (played < 0 && System.nanoTime() / 1000 < origin + 4_000_000) {
        if (delivery == Delivery.BURST_WITH_LOSS && packet == stallPacket + 2)
          packet += 32;
        long pts = origin + durationUs((long) packet * FRAMES);
        long arrival = pts;
        if (packet >= stallPacket)
          arrival = delivery == Delivery.CONSTANT_DELAY ? pts + stallUs : Math.max(resumeAt, pts);
        if (System.nanoTime() / 1000 >= arrival) {
          long before = written.getLong(output);
          pcm.position(offset);
          offset += output.write(pcm, pts, offset);
          if (packet == markerPacket && marker < 0 && written.getLong(output) > before)
            marker = before;
          if (offset == pcm.limit()) {
            if (++packet == stallPacket)
              beforeStall = written.getLong(output);
            offset = 0;
          }
        }
        output.pump();
        long head = Integer.toUnsignedLong(track.getPlaybackHeadPosition());
        if (marker >= 0 && head > marker)
          played = System.nanoTime() / 1000 - durationUs(head - marker);
        Thread.sleep(2);
      }
      if (played < 0)
        throw new AssertionError("Live marker never played after " + delivery);
      long markerPts = origin + durationUs((long) markerPacket * FRAMES);
      if (delivery != Delivery.CONSTANT_DELAY) {
        checkTiming("Backlog recovery " + delivery, played, markerPts + delay * 1000L);
      } else {
        long framesPlayed = marker - beforeStall;
        if (framesPlayed < (markerPacket - stallPacket) * FRAMES * 9 / 10)
          throw new AssertionError("Dropped continuously arriving audio: only " + framesPlayed + " frames");
        System.out.println("Continuously late stream kept " + framesPlayed + " frames before the marker");
      }
    }
  }
  public static void main(String[] args) throws Exception {
    run(0, 700);
    run(60, 700);
    run(3000, 250);
    run(3000, 4200);
    run(5000, 850);
    for (Delivery delivery : Delivery.values()) runLateDelivery(delivery);
    System.exit(0);
  }
}
