package net.x8max.player;

import android.content.res.Resources;
import java.io.*;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicBoolean;

/** All mutations serialize on this object. Names supplied by clients never become paths. */
final class Library {
  static final long MOVIE_LIMIT = 2_000_000_000L, SUB_LIMIT = 2_000_000L, RESERVE = 128L << 20;
  final File dir, movie;
  final AtomicBoolean changing = new AtomicBoolean();
  Library(File dir, Resources language) throws IOException {
    this.dir = dir;
    if (!dir.isDirectory() && !dir.mkdirs())
      throw new IOException(language.getString(R.string.storage_unavailable));
    movie = new File(dir, "movie");
    File[] parts = dir.listFiles((d, n) -> n.endsWith(".part"));
    if (parts != null)
      for (File f : parts) delete(language, f);
  }
  File[] subtitles() {
    File[] files = dir.listFiles((d, n) -> n.matches("sub-[0-9]+[.]srt"));
    if (files == null)
      return new File[0];
    Arrays.sort(files, Comparator.comparing(File::getName));
    return files;
  }
  private static void delete(Resources language, File f) throws IOException {
    if (f.exists() && !f.delete())
      throw new IOException(language.getString(R.string.delete_failed, f.getName()));
  }
  synchronized void clear(Resources language) throws IOException {
    delete(language, movie);
    for (File f : subtitles()) delete(language, f);
  }
  synchronized void receive(Resources language, boolean sub, long length, InputStream input,
      Runnable beforeReplace) throws IOException {
    if (length <= 0 || length > (sub ? SUB_LIMIT : MOVIE_LIMIT))
      throw new IOException(language.getString(R.string.invalid_size));
    File[] subs = subtitles();
    if (sub && (!movie.isFile() || subs.length >= 16))
      throw new IOException(language.getString(R.string.sub_limit));
    long space = dir.getUsableSpace() + (sub ? 0 : movie.length());
    if (length > space - RESERVE)
      throw new IOException(language.getString(R.string.no_space));
    if (!sub) {
      beforeReplace.run();
      clear(language);
    }
    File target = sub ? new File(dir, "sub-" + System.currentTimeMillis() + ".srt") : movie;
    File part = new File(dir, "upload.part");
    try {
      try (FileOutputStream out = new FileOutputStream(part)) {
        byte[] buf = new byte[64 * 1024];
        long left = length;
        while (left > 0) {
          int n = input.read(buf, 0, (int) Math.min(left, buf.length));
          if (n < 0)
            throw new EOFException(language.getString(R.string.upload_interrupted));
          out.write(buf, 0, n);
          left -= n;
        }
      }
      if (!part.renameTo(target))
        throw new IOException(language.getString(R.string.save_failed));
    } finally {
      delete(language, part);
    }
  }
}
