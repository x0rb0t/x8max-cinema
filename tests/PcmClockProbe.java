package net.x8max.player;

/** Exercise two independent clocks without waiting for a long movie or changing an audio device. */
public final class PcmClockProbe {
  private static void run(int rate, int ppm, long routeLatencyNs, boolean pause, boolean quantized) {
    PcmClock clock = new PcmClock(rate);
    int applied = rate;
    double position = 0xffff0000L, origin = position, maxError = 0, error = 0;
    long time = 3_000_000_000L + routeLatencyNs;
    int second = 0;
    while (second <= 120) {
      if (pause && second == 60) {
        time += 5_000_000_000L;
        clock.reset();
      }
      if (second % 10 == 0) {
        // A playback-head fallback can move in mixer-sized steps; hardware timestamps are finer.
        long frame = quantized ? (long) position / 240 * 240 : (long) position;
        applied = clock.rateFor(frame & 0xffffffffL, time, applied);
        if (Math.abs(applied - rate) > rate / 200)
          throw new AssertionError("Correction exceeded 0.5%");
      }
      error = (position - origin) / rate - second;
      maxError = Math.max(maxError, Math.abs(error));
      position += applied * (1 + ppm / 1_000_000.0);
      time += 1_000_000_000L;
      second++;
    }
    System.out.printf("%d Hz %+d ppm: baseline %+.0f ms, corrected %+.1f ms, peak %.1f ms%n",
        rate, ppm, 120 * ppm / 1000.0, error * 1000, maxError * 1000);
    if (maxError > 0.050 || Math.abs(error) > 0.014)
      throw new AssertionError("Continuous playback drift exceeded tolerance");
    if (ppm == 0 && !quantized && applied != rate)
      throw new AssertionError("Constant output latency changed the playback rate");
  }
  public static void main(String[] args) {
    run(44100, -2000, 0, false, false);
    run(44100, 2000, 220_000_000L, false, false);
    run(48000, -1000, 220_000_000L, true, true);
    run(48000, 1000, 0, false, true);
    run(44100, 0, 220_000_000L, true, false);
  }
}
