package net.x8max.player;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;

/** Shared by the network callbacks and codec pump under the receiver's packets lock. */
final class EncodedQueue {
  static final class Unit {
    byte[] data = new byte[0], sps, pps;
    int size, type, owners;
    long pts;
    int[] shape;
  }
  final ArrayDeque<Unit> ready = new ArrayDeque<>();
  private final ArrayDeque<Unit> spare = new ArrayDeque<>();
  private final int maxPackets, maxBytes;
  private int bytes;
  EncodedQueue(int maxPackets, int maxBytes) {
    this.maxPackets = maxPackets;
    this.maxBytes = maxBytes;
  }
  Unit copy(int type, ByteBuffer source, long pts) {
    int size = source.remaining();
    Unit p = spare.poll();
    if (p == null)
      p = new Unit();
    if (p.data.length < size || p.data.length > Math.max(4096, size * 2))
      p.data = new byte[size];
    source.get(p.data, 0, size);
    p.size = size;
    p.type = type;
    p.pts = pts;
    p.owners = 1;
    return p;
  }
  boolean fits(Unit p) {
    return ready.size() < maxPackets && bytes + p.data.length <= maxBytes;
  }
  void add(Unit p) {
    p.owners++;
    ready.add(p);
    bytes += p.data.length;
  }
  void release(Unit p) {
    if (--p.owners != 0)
      return;
    p.sps = p.pps = null;
    p.shape = null;
    if (spare.size() < 12 && p.data.length <= 262144)
      spare.add(p);
  }
  void remove() {
    Unit p = ready.remove();
    bytes -= p.data.length;
    release(p);
  }
  void clear() {
    while (!ready.isEmpty()) remove();
  }
}

/** The decoder queue and the replayable groups of pictures share packet storage. */
final class MirrorFrames {
  private static final int MAX_HISTORY_PACKETS = 240, MAX_HISTORY_BYTES = 8 << 20;
  private static final class Gop {
    final long startPts;
    final ArrayDeque<EncodedQueue.Unit> frames = new ArrayDeque<>();
    Gop(long startPts) {
      this.startPts = startPts;
    }
  }
  final EncodedQueue queue = new EncodedQueue(320, 24 << 20);
  private final ArrayDeque<Gop> history = new ArrayDeque<>();
  private byte[] sps, pps;
  private int bytes, count;
  private boolean historyGap, needLiveKey = true;

  private static int retainedBytes(EncodedQueue.Unit p) {
    return p.data.length + (p.sps == null ? 0 : p.sps.length + p.pps.length);
  }
  private static int start(byte[] b, int pos, int end) {
    for (int i = pos; i + 3 < end; i++)
      if (b[i] == 0 && b[i + 1] == 0 && (b[i + 2] == 1 || (b[i + 2] == 0 && b[i + 3] == 1)))
        return i;
    return end;
  }
  void remember(EncodedQueue.Unit p) {
    byte[] b = p.data;
    int pos = start(b, 0, p.size);
    while (pos < p.size) {
      int header = pos + (b[pos + 2] == 1 ? 3 : 4);
      if (header >= p.size)
        break;
      int type = b[header] & 31;
      if (type >= 1 && type <= 5) {
        if (type == 5 && sps != null && pps != null) {
          p.sps = sps;
          p.pps = pps;
        }
        break; // Ordinary slice: no scan through the video payload.
      }
      int next = start(b, header + 1, p.size);
      if ((type == 7 || type == 8) && next - pos <= 65536) {
        byte[] config = Arrays.copyOfRange(b, pos, next);
        if (type == 7)
          sps = config;
        else
          pps = config;
      }
      pos = next;
    }
    int size = retainedBytes(p);
    if (size > MAX_HISTORY_BYTES) {
      historyGap = true;
      return;
    }
    if (p.sps != null) {
      history.addLast(new Gop(p.pts));
      historyGap = false;
    } else if (history.isEmpty() || historyGap) {
      return;
    }
    while (count >= MAX_HISTORY_PACKETS || bytes + size > MAX_HISTORY_BYTES) {
      if (history.size() == 1) {
        // Keep the decodable prefix for a static screen. A running decoder can still consume live frames.
        historyGap = true;
        return;
      }
      forgetOldest();
    }
    p.owners++;
    history.getLast().frames.addLast(p);
    count++;
    bytes += size;
  }
  /** Returns false if the decoder queue overflowed and must be rebuilt. */
  boolean enqueueLive(EncodedQueue.Unit p) {
    if (needLiveKey && p.sps == null)
      return true;
    needLiveKey = false;
    if (!queue.fits(p))
      return false;
    queue.add(p);
    return true;
  }
  /** Skip only whole chains of overdue pictures that the current decoder no longer needs. */
  void skipToKey(long cutoffNs, byte[] decoderSps, byte[] decoderPps) {
    EncodedQueue.Unit key = null;
    for (EncodedQueue.Unit frame : queue.ready) {
      if (frame.pts <= cutoffNs && frame.sps != null && Arrays.equals(frame.sps, decoderSps)
          && Arrays.equals(frame.pps, decoderPps))
        key = frame;
    }
    if (key != null) {
      while (queue.ready.element() != key) queue.remove();
    }
  }
  /** Rebuild from the nearest preceding IDR, or the oldest available IDR when the cutoff predates history. */
  long replay(long cutoffNs) {
    queue.clear();
    needLiveKey = historyGap || history.isEmpty();
    if (history.isEmpty())
      return Long.MIN_VALUE;
    Gop start = history.getFirst();
    for (Gop gop : history)
      if (gop.startPts <= cutoffNs && gop.startPts >= start.startPts)
        start = gop;
    boolean include = false;
    for (Gop gop : history) {
      if (gop == start)
        include = true;
      if (include)
        for (EncodedQueue.Unit p : gop.frames) queue.add(p);
    }
    return start.startPts;
  }
  private void forgetOldest() {
    for (EncodedQueue.Unit p : history.removeFirst().frames) {
      bytes -= retainedBytes(p);
      count--;
      queue.release(p);
    }
  }
  void reset() {
    queue.clear();
    resetHistory();
  }
  private void clearFrames() {
    while (!history.isEmpty()) forgetOldest();
    needLiveKey = true;
    historyGap = false;
  }
  /** Keep the parameter sets because the sender may send the next IDR without repeating them. */
  void discardUntilKeyframe() {
    queue.clear();
    clearFrames();
  }
  void resetHistory() {
    clearFrames();
    sps = pps = null;
  }
}

/** Recent compressed audio can be replayed at a new deadline when timing, output, or mode changes. */
final class RecentAudio {
  final EncodedQueue queue = new EncodedQueue(1024, 2 << 20);
  private final ArrayDeque<EncodedQueue.Unit> history = new ArrayDeque<>();
  private int bytes;
  void remember(EncodedQueue.Unit p) {
    while (!history.isEmpty()
        && (history.size() >= 1024 || bytes + p.data.length > (2 << 20)
            || history.element().pts < p.pts - 5_750_000_000L)) {
      EncodedQueue.Unit old = history.remove();
      bytes -= old.data.length;
      queue.release(old);
    }
    history.add(p);
    p.owners++;
    bytes += p.data.length;
  }
  void replayFrom(long pts) {
    queue.clear();
    for (EncodedQueue.Unit p : history)
      if (p.pts >= pts)
        queue.add(p);
  }
  void reset() {
    queue.clear();
    while (!history.isEmpty()) queue.release(history.remove());
    bytes = 0;
  }
}
