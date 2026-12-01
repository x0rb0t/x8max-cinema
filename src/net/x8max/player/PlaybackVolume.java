package net.x8max.player;

import android.content.SharedPreferences;

final class PlaybackVolume {
  interface Output {
    void apply(float gain);
  }
  private final SharedPreferences prefs;
  private final Runnable changed;
  private float db, audibleDb;
  private Output output;

  PlaybackVolume(SharedPreferences prefs, Runnable changed) {
    this.prefs = prefs;
    this.changed = changed;
    db = prefs.getFloat("volumeDb", 0f);
    audibleDb = db > -30f ? db : prefs.getFloat("lastAudibleDb", -12f);
  }
  synchronized float db() {
    return db;
  }
  synchronized int percent() {
    return db <= -30f ? 0 : Math.max(1, Math.round((db + 30f) * 100f / 30f));
  }
  private float gain() {
    return db <= -30f ? 0f : (float) Math.pow(10, db / 20f);
  }
  synchronized void attach(Output target) {
    if (target != null)
      target.apply(gain());
    output = target;
  }
  synchronized void setDb(float value) {
    if (!Float.isFinite(value))
      return;
    value = Math.max(-144f, Math.min(0f, value));
    if (db == value)
      return;
    db = value;
    if (db > -30f)
      audibleDb = db;
    if (output != null)
      output.apply(gain());
    prefs.edit().putFloat("volumeDb", db).putFloat("lastAudibleDb", audibleDb).apply();
    changed.run();
  }
  void setPercent(int percent) {
    setDb(percent == 0 ? -144f : (percent - 100) * 0.3f);
  }
  synchronized void mute(boolean mute) {
    if (mute != (db <= -30f))
      setDb(mute ? -144f : audibleDb);
  }
}
