package net.x8max.player;

import android.media.*;
import java.nio.ByteBuffer;

/** Buffer PCM in the platform track. Its sample clock provides continuous playout between bursts. */
final class PcmOutput implements AutoCloseable {
  private final AudioTrack track;
  private final AudioTimestamp timestamp = new AudioTimestamp();
  private final PcmClock clock;
  private final int rate, frameSize, startFrames, channels, encoding;
  private int delayMs;
  private long holdUntilNs;
  private int playbackRate, route = -1, lastUnderruns;
  private long nextClockPoll;
  private boolean hardwareTimestamp, rateRejected;
  private final ByteBuffer silence;
  private long written, firstFrame, firstPts, lastWriteNs;
  // Ignore normal NTP corrections. Beyond this bound, preserve gaps and remove overlapping samples.
  private static final long TOLERANCE_US = 32_000;
  private boolean started, drained, fillingGap, recoveringLate;
  PcmOutput(MediaFormat format, int delayMs) {
    this.delayMs = delayMs;
    rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
    playbackRate = rate;
    clock = new PcmClock(rate);
    channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
    if (channels != 1 && channels != 2)
      throw new IllegalArgumentException("PCM channel count: " + channels);
    encoding = pcmEncoding(format);
    int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
    int bytes = encoding == AudioFormat.ENCODING_PCM_FLOAT ? 4 : 2;
    frameSize = channels * bytes;
    silence = ByteBuffer.allocateDirect(rate / 20 * frameSize);
    // Older Android starts a streaming track only after filling its hardware-dependent threshold.
    // On those versions its capacity also limits the initial delay.
    boolean configurableStart = android.os.Build.VERSION.SDK_INT >= 31;
    int capacityFrames = configurableStart ? rate * 3 / 4 : rate / 25;
    int capacity = Math.max(AudioTrack.getMinBufferSize(rate, mask, encoding), capacityFrames * frameSize);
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
    startFrames =
        configurableStart ? track.setStartThresholdInFrames(rate / 25) : track.getBufferSizeInFrames();
  }
  private static int pcmEncoding(MediaFormat format) {
    return format.containsKey(MediaFormat.KEY_PCM_ENCODING) ? format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                                                            : AudioFormat.ENCODING_PCM_16BIT;
  }
  boolean matches(MediaFormat format) {
    return format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == rate
        && format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == channels && pcmEncoding(format) == encoding;
  }
  void setDelay(int nextMs) {
    if (nextMs == delayMs)
      return;
    long now = System.nanoTime();
    int delta = nextMs - delayMs;
    delayMs = nextMs;
    clock.reset();
    nextClockPoll = 0;
    if (delta > 0) {
      checkDrained(now);
      if (started && !drained) {
        if (holdUntilNs == 0)
          track.pause();
        holdUntilNs = Math.max(now, holdUntilNs) + delta * 1_000_000L;
      }
    } else {
      if (started && holdUntilNs == 0)
        track.pause();
      track.flush();
      holdUntilNs = written = firstFrame = firstPts = lastWriteNs = 0;
      started = drained = fillingGap = recoveringLate = false;
    }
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
    if (bytes > 0)
      lastWriteNs = System.nanoTime();
    written += bytes / frameSize;
    return bytes;
  }
  private long durationUs(long frames) {
    return frames * 1_000_000L / rate;
  }
  private long queuedFrames() {
    return (written - Integer.toUnsignedLong(track.getPlaybackHeadPosition())) & 0xffffffffL;
  }
  // Once the last sample has really left the queue, the track's sample clock stops advancing.
  // The next burst must start on the shared AirPlay clock again, even if Android auto-restarts the track.
  private void checkDrained(long now) {
    if (started && !drained && holdUntilNs == 0 && now - lastWriteNs >= TOLERANCE_US * 1000
        && queuedFrames() == 0) {
      drained = true;
      clock.reset();
      nextClockPoll = 0;
    }
  }
  int write(ByteBuffer data, long ptsUs, int consumed) {
    if (!data.hasRemaining())
      return 0;
    long now = System.nanoTime();
    checkDrained(now);
    long sampleUs = ptsUs + durationUs(consumed / frameSize);
    long dueUs = sampleUs + delayMs * 1000L;
    if (drained) {
      // An empty PLAYING track resumes on write. Waiting here avoids a blocking driver pause/flush
      // on the same thread that releases video frames.
      if (now / 1000 < dueUs)
        return 0;
      int accepted = put(data, data.remaining());
      if (accepted > 0) {
        firstFrame = written - accepted / frameSize;
        firstPts = sampleUs;
        drained = false;
        fillingGap = false;
        recoveringLate = now / 1000 - dueUs > TOLERANCE_US;
        logStart(now);
      }
      return accepted;
    }
    if (written == 0) {
      firstPts = sampleUs;
      recoveringLate = now / 1000 - dueUs > TOLERANCE_US;
    }
    if (recoveringLate) {
      long queued = queuedFrames();
      long tailPts = now / 1000 + durationUs(queued) - delayMs * 1000L;
      // When packets were lost during the stall, the elapsed portion of that PTS gap
      // has already been silent. Only a gap beyond the current playback tail needs PCM.
      firstPts = Math.max(firstPts, Math.min(tailPts, sampleUs) - durationUs(written - firstFrame));
      long lateUs = tailPts - sampleUs;
      if (lateUs <= TOLERANCE_US) {
        recoveringLate = false;
      } else if (queued >= startFrames || (written - firstFrame > queued && queued >= rate / 50)) {
        // A burst can contain old packets accumulated during a stall. Keep enough real PCM for
        // playback before trimming anything, including when a low-latency stream arrives late.
        int frames = (int) Math.min(lateUs * rate / 1_000_000L, data.remaining() / frameSize);
        firstPts = sampleUs + durationUs(frames) - durationUs(written - firstFrame);
        data.position(data.position() + frames * frameSize);
        return frames * frameSize;
      }
    }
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
    if (holdUntilNs != 0) {
      if (now < holdUntilNs)
        return;
      track.play();
      holdUntilNs = 0;
    }
    checkDrained(now);
    if (started) {
      if (!drained && now >= nextClockPoll)
        adjustRate(now);
      return;
    }
    if (written == 0)
      return;
    if (now < (firstPts + delayMs * 1000L) * 1000L)
      return;
    track.play();
    started = true;
    logStart(now);
  }
  private void adjustRate(long now) {
    boolean timestamped = track.getTimestamp(timestamp);
    long frame =
        timestamped ? timestamp.framePosition : Integer.toUnsignedLong(track.getPlaybackHeadPosition());
    AudioDeviceInfo device = track.getRoutedDevice();
    int currentRoute = device == null ? 0 : device.getId();
    int underruns = track.getUnderrunCount();
    boolean changedRoute = route != currentRoute;
    if (changedRoute || timestamped != hardwareTimestamp || underruns != lastUnderruns)
      clock.reset();
    if (changedRoute)
      rateRejected = false;
    route = currentRoute;
    hardwareTimestamp = timestamped;
    lastUnderruns = underruns;
    nextClockPoll = now + (frame == 0 ? 1_000_000_000L : 10_000_000_000L);
    int target = frame == 0 ? playbackRate
                            : clock.rateFor(frame, timestamped ? timestamp.nanoTime : now, playbackRate);
    if (changedRoute)
      target = rate;
    if (target != playbackRate && !rateRejected) {
      if (track.setPlaybackRate(target) == AudioTrack.SUCCESS)
        playbackRate = target;
      else {
        rateRejected = true;
        android.util.Log.w("X8Audio", "Output route rejected clock correction");
      }
    }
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
