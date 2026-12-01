package net.x8max.player;

import android.media.*;
import java.nio.ByteBuffer;

/** Buffer PCM in the platform track. Its sample clock provides continuous playout between bursts. */
final class PcmOutput implements AutoCloseable {
  private final AudioTrack track;
  private final int rate, frameSize, delayMs;
  private final ByteBuffer silence;
  private long written, firstFrame, firstPts, startedNs;
  // Ignore normal NTP corrections. Beyond this bound, preserve gaps and remove overlapping samples.
  private static final long TOLERANCE_US = 32_000;
  private boolean started, drained, fillingGap;
  PcmOutput(MediaFormat format, int delayMs) {
    this.delayMs = delayMs;
    rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
    int count = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
    if (count != 1 && count != 2)
      throw new IllegalArgumentException("PCM channel count: " + count);
    int encoding = format.containsKey(MediaFormat.KEY_PCM_ENCODING)
        ? format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        : AudioFormat.ENCODING_PCM_16BIT;
    int mask = count == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
    int bytes = encoding == AudioFormat.ENCODING_PCM_FLOAT ? 4 : 2;
    frameSize = count * bytes;
    silence = ByteBuffer.allocateDirect(rate / 20 * frameSize);
    int capacity = Math.max(AudioTrack.getMinBufferSize(rate, mask, encoding), rate * frameSize * 3 / 4);
    track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                                        .setUsage(AudioAttributes.USAGE_MEDIA)
                                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                                    .setSampleRate(rate)
                                    .setEncoding(encoding)
                                    .setChannelMask(mask)
                                    .build())
                .setBufferSizeInBytes(capacity)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
    // Keep a small platform start threshold. The software pre-roll below sets the actual target.
    if (android.os.Build.VERSION.SDK_INT >= 31)
      track.setStartThresholdInFrames(rate / 25);
  }
  void setGain(float gain) {
    int status = track.setVolume(gain);
    if (status != AudioTrack.SUCCESS)
      throw new IllegalStateException("AudioTrack.setVolume: " + status);
    android.util.Log.i("X8Volume", "AudioTrack gain " + gain);
  }
  private int put(ByteBuffer data, int bytesToWrite) {
    int bytes = track.write(data, bytesToWrite, AudioTrack.WRITE_NON_BLOCKING);
    if (bytes < 0)
      throw new IllegalStateException("AudioTrack " + bytes);
    written += bytes / frameSize;
    return bytes;
  }
  private long durationUs(long frames) {
    return frames * 1_000_000L / rate;
  }
  // Once the last sample has really left the queue, the track's sample clock stops advancing.
  // The next burst must start on the shared AirPlay clock again, even if Android auto-restarts the track.
  private void checkDrained(long now) {
    if (!started || drained || now < startedNs + (durationUs(written - firstFrame) + TOLERANCE_US) * 1000)
      return;
    long queued = (written - Integer.toUnsignedLong(track.getPlaybackHeadPosition())) & 0xffffffffL;
    drained = queued == 0;
  }
  int write(ByteBuffer data, long ptsUs, int consumed) {
    if (!data.hasRemaining())
      return 0;
    long now = System.nanoTime();
    checkDrained(now);
    long sampleUs = ptsUs + durationUs(consumed / frameSize);
    if (drained) {
      // An empty PLAYING track resumes on write. Waiting here avoids a blocking driver pause/flush
      // on the same thread that releases video frames.
      if (now < (sampleUs + delayMs * 1000L) * 1000L)
        return 0;
      int accepted = put(data, data.remaining());
      if (accepted > 0) {
        firstFrame = written - accepted / frameSize;
        firstPts = sampleUs;
        startedNs = now;
        drained = false;
        fillingGap = false;
        logStart(now);
      }
      return accepted;
    }
    if (written == 0)
      firstPts = sampleUs;
    long gapUs = sampleUs - (firstPts + durationUs(written - firstFrame));
    if (gapUs > TOLERANCE_US || fillingGap) {
      // The next AAC frame may already be here while pre-pause samples are still buffered.
      // Put silence between the segments on the sample clock, preserving the old audio tail.
      long frames = (gapUs * rate + 500_000L) / 1_000_000L;
      if (frames > 0) {
        silence.clear();
        int bytes = put(silence, (int) Math.min(frames, silence.capacity() / frameSize) * frameSize);
        fillingGap = bytes / frameSize < frames;
        if (fillingGap)
          return 0;
      } else {
        fillingGap = false;
      }
    }
    if (gapUs < -TOLERANCE_US) {
      long frames = -gapUs * rate / 1_000_000L;
      int overlap = (int) Math.min(frames, data.remaining() / frameSize) * frameSize;
      data.position(data.position() + overlap);
      return overlap + (data.hasRemaining() ? put(data, data.remaining()) : 0);
    }
    return put(data, data.remaining());
  }
  void pump() {
    long now = System.nanoTime();
    checkDrained(now);
    if (started || written == 0)
      return;
    if (now < (firstPts + delayMs * 1000L) * 1000L)
      return;
    track.play();
    startedNs = now;
    started = true;
    logStart(now);
  }
  private void logStart(long now) {
    android.util.Log.i("X8Audio",
        "Playback started at " + (now / 1000 - firstPts) / 1000 + " ms; target " + delayMs + " ms");
  }
  int underruns() {
    return track.getUnderrunCount();
  }
  public void close() {
    track.release();
  }
}
