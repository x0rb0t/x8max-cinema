package net.x8max.player;

import java.nio.ByteBuffer;

/** Host-only regression checks. Compile together with EncodedQueue.java and run this class. */
public final class EncodedQueueProbe {
  private static final long ORIGIN = 10_000_000_000L;
  private static final byte[] KEY = {0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 1, 0x65, 3};
  private static final byte[] DELTA = {0, 0, 1, 0x41, 4};

  private static long pts(int frame) {
    return ORIGIN + frame * 1_000_000_000L / 30;
  }
  private static void check(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }
  private static EncodedQueue.Unit video(MirrorFrames mirror, int frame, boolean key, int size, boolean live) {
    byte[] nal = key ? KEY : DELTA;
    ByteBuffer encoded = ByteBuffer.allocate(Math.max(size, nal.length));
    encoded.put(nal).rewind();
    EncodedQueue.Unit p = mirror.queue.copy(0, encoded, pts(frame));
    mirror.remember(p);
    if (live) check(mirror.enqueueLive(p), "Unexpected live queue overflow");
    mirror.queue.release(p);
    return p;
  }
  private static void replayAcrossKeys() {
    MirrorFrames mirror = new MirrorFrames();
    RecentAudio audio = new RecentAudio();
    check(mirror.replay(pts(0)) == Long.MIN_VALUE, "No video yet");
    for (int i = 0; i < 195; i++) {
      video(mirror, i, i % 30 == 0, 0, false);
      EncodedQueue.Unit a = audio.queue.copy(8, ByteBuffer.wrap(new byte[8]), pts(i));
      audio.remember(a);
      audio.queue.release(a);
    }
    // At 6.5 seconds and a 3-second delay, the decoder needs the IDR at second 3.
    long cutoff = pts(195) - 3_000_000_000L;
    check(mirror.replay(cutoff) == pts(90), "Lost the IDR preceding the playout deadline");
    int expected = 90;
    for (EncodedQueue.Unit p : mirror.queue.ready) {
      check(p.pts == pts(expected), "Missing video from the replay interval");
      check((p.sps != null) == (expected % 30 == 0), "Wrong keyframe configuration");
      expected++;
    }
    check(expected == 195, "Replay missed the newest frames");
    audio.replayFrom(cutoff);
    check(audio.queue.ready.element().pts == cutoff, "Audio must start at the requested deadline");
    check(mirror.replay(pts(150)) == pts(150), "An IDR exactly at the cutoff must be selected");
    check(mirror.replay(pts(-30)) == pts(0), "A short cache must start at its oldest IDR");
    check(mirror.replay(pts(240)) == pts(180), "A paused screen must use its last available GOP");
  }
  private static void evictEntireGops() {
    MirrorFrames mirror = new MirrorFrames();
    for (int i = 0; i < 300; i++) video(mirror, i, i % 30 == 0, 0, false);
    check(mirror.replay(pts(0)) == pts(60), "Eviction must leave a decodable oldest GOP");
    check(mirror.queue.ready.size() == 240, "Packet history must remain bounded");
    check(mirror.queue.ready.element().sps != null, "Replay began on a dependent frame");
    mirror.reset();
    check(mirror.replay(pts(300)) == Long.MIN_VALUE, "A new session must start empty");
  }
  private static void longGop(int frames, int bytes) {
    MirrorFrames mirror = new MirrorFrames();
    EncodedQueue.Unit first = video(mirror, 0, true, bytes, true);
    mirror.queue.remove();
    for (int i = 1; i <= frames; i++) {
      video(mirror, i, false, bytes, true);
      check(mirror.queue.ready.size() == 1, "A continuous live decoder may read beyond the cache limit");
      mirror.queue.remove();
    }
    check(mirror.replay(pts(frames)) == pts(0), "Overflow discarded the last decodable picture sequence");
    check(mirror.queue.ready.size() == frames, "Replay should contain the intact prefix");
    check(mirror.queue.ready.element() == first, "A packet referenced by history was recycled");
    video(mirror, frames + 1, false, 0, true);
    check(mirror.queue.ready.size() == frames, "A dependent packet crossed a gap in replayed history");
    video(mirror, frames + 2, true, 0, true);
    video(mirror, frames + 3, false, 0, true);
    check(mirror.queue.ready.size() == frames + 2, "A fresh IDR must reopen the live path");
    check(mirror.replay(pts(frames + 3)) == pts(frames + 2), "Missing new independent GOP");
    check(mirror.queue.ready.size() == 2, "Replay mixed the old prefix with the new GOP");
    mirror.reset();
    check(first.owners == 0, "Reset leaked an old video packet");
  }
  private static void overflowWithInputInFlight() {
    MirrorFrames mirror = new MirrorFrames();
    EncodedQueue.Unit inFlight = video(mirror, 0, true, 0, true);
    inFlight.owners++;
    for (int i = 1; i < 320; i++) video(mirror, i, i % 30 == 0, 0, true);
    EncodedQueue.Unit extra = mirror.queue.copy(0, ByteBuffer.wrap(DELTA), pts(320));
    mirror.remember(extra);
    check(!mirror.enqueueLive(extra), "A full decoder queue must request a restart");
    mirror.queue.release(extra);
    mirror.queue.clear();
    check(inFlight.owners == 1 && inFlight.sps != null, "Eviction recycled a packet still used by the codec");
    mirror.queue.release(inFlight);
    check(mirror.replay(pts(230)) == pts(210), "A queue restart selected the wrong IDR");
    check(mirror.queue.ready.size() == 111, "A queue restart lost its newest packet");
    check(mirror.queue.ready.element().sps != null, "Rebuilt queue lost its initial IDR");
  }
  private static void decoderFailureAndSessionReset() {
    MirrorFrames mirror = new MirrorFrames();
    video(mirror, 0, true, 0, true);
    mirror.discardUntilKeyframe();
    video(mirror, 1, false, 0, true);
    check(mirror.queue.ready.isEmpty(), "Damaged history must wait for an independent picture");
    check(mirror.replay(pts(1)) == Long.MIN_VALUE, "Recovery kept the damaged history");
    byte[] bareIdr = {0, 0, 1, 0x65, 3};
    EncodedQueue.Unit next = mirror.queue.copy(0, ByteBuffer.wrap(bareIdr), pts(2));
    mirror.remember(next);
    check(next.sps != null && next.pps != null, "Decoder recovery discarded unchanged parameter sets");
    check(mirror.enqueueLive(next), "Recovered IDR could not be queued");
    mirror.queue.release(next);
    check(mirror.replay(pts(2)) == pts(2), "Decoder recovery missed the next bare IDR");

    mirror.reset();
    EncodedQueue.Unit unconfigured = mirror.queue.copy(0, ByteBuffer.wrap(bareIdr), pts(3));
    mirror.remember(unconfigured);
    mirror.enqueueLive(unconfigured);
    mirror.queue.release(unconfigured);
    check(mirror.queue.ready.isEmpty(), "A new sender inherited the previous parameter sets");
    check(mirror.replay(pts(3)) == Long.MIN_VALUE, "Unconfigured IDR entered the new session history");
  }
  private static void shortenLiveDelay() {
    MirrorFrames mirror = new MirrorFrames();
    EncodedQueue.Unit first = video(mirror, 0, true, 0, true);
    for (int i = 1; i < 80; i++) video(mirror, i, i % 30 == 0, 0, true);
    mirror.skipToKey(pts(58), new byte[]{9}, first.pps);
    check(mirror.queue.ready.element() == first, "Skipped across a codec configuration change");
    mirror.skipToKey(pts(58), first.sps, first.pps);
    check(mirror.queue.ready.element().pts == pts(30), "Shorter delay skipped past its target picture");
    check(mirror.replay(pts(10)) == pts(0), "Shortening delay discarded the detached-mode history");
  }
  public static void main(String[] args) {
    shortenLiveDelay();
    replayAcrossKeys();
    evictEntireGops();
    longGop(240, 0);
    longGop(2, 3 << 20);
    overflowWithInputInFlight();
    decoderFailureAndSessionReset();
    System.out.println("Encoded queue replay checks passed");
  }
}
