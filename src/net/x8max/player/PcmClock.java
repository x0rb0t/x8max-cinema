package net.x8max.player;

/** Adjust a PCM track's sample rate from changes in its reported frame position and time. */
final class PcmClock {
  private final int nominal;
  private long lastFrame, lastNs, phaseNs;

  PcmClock(int nominal) {
    this.nominal = nominal;
  }
  void reset() {
    lastNs = 0;
    phaseNs = 0;
  }
  int rateFor(long frame, long timeNs, int currentRate) {
    long elapsed = timeNs - lastNs;
    long frames = (frame - lastFrame) & 0xffffffffL;
    long error = elapsed - frames * 1_000_000_000L / nominal;
    boolean first = lastNs == 0;
    lastFrame = frame;
    lastNs = timeNs;
    // A stopped or discontinuous playback head establishes a new starting point.
    if (first || elapsed <= 0 || elapsed > 25_000_000_000L || Math.abs(error) > 100_000_000L) {
      phaseNs = 0;
      return currentRate;
    }
    phaseNs = Math.max(-150_000_000L, Math.min(150_000_000L, phaseNs + error));
    // Correct both the measured speed and the error accumulated since the initial observation.
    // The difference between timestamps excludes constant latency in the speaker or Bluetooth path.
    double adjustment = 0.6 * error / elapsed + phaseNs / 30_000_000_000.0;
    int step = (int) Math.round(nominal * Math.max(-0.0025, Math.min(0.0025, adjustment)));
    if (Math.abs(step) < nominal / 10_000)
      return currentRate;
    int limit = nominal / 200;
    return Math.max(nominal - limit, Math.min(nominal + limit, currentRate + step));
  }
}
