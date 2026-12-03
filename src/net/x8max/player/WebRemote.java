package net.x8max.player;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.util.Log;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/** Single-request HTTP/1.1 connections and fixed, authenticated routes on the local interface. */
final class WebRemote implements AutoCloseable {
  interface Actions {
    String state(Resources language) throws Exception;
    void command(String cmd, String value, Resources language) throws Exception;
    void beforeReplace();
    void replacementFailed() throws Exception;
    void uploaded(boolean sub, String name);
  }
  final String token;
  final ServerSocket server;
  private final Library files;
  private final Actions actions;
  private final byte[] icon;
  private final Map<String, Resources> languages = new LinkedHashMap<>();
  private final ThreadPoolExecutor pool =
      new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4));
  private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
  WebRemote(Context context, InetAddress addr, byte[] icon, Library files, Actions actions,
      android.content.SharedPreferences prefs) throws IOException {
    this.files = files;
    for (String tag : Arrays.asList("en", "ru", "es")) {
      Configuration config = new Configuration(context.getResources().getConfiguration());
      config.setLocale(Locale.forLanguageTag(tag));
      languages.put(tag, context.createConfigurationContext(config).getResources());
    }
    this.icon = icon;
    this.actions = actions;
    String saved = prefs.getString("webKey", null);
    if (saved == null) {
      byte[] random = new byte[9];
      new SecureRandom().nextBytes(random);
      saved = android.util.Base64.encodeToString(random,
          android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
      if (!prefs.edit().putString("webKey", saved).commit())
        throw new IOException(context.getString(R.string.save_code_error));
    }
    token = saved;
    ServerSocket s = new ServerSocket();
    try {
      s.setReuseAddress(true);
      s.bind(new InetSocketAddress(addr, 8088), 8);
    } catch (IOException e) {
      s.close();
      throw e;
    }
    server = s;
    new Thread(this::listen, "X8-web").start();
  }
  String address() {
    return "http://" + server.getInetAddress().getHostAddress() + ":" + server.getLocalPort() + "/#" + token;
  }
  private void listen() {
    while (!server.isClosed()) {
      try {
        Socket s = server.accept();
        s.setSoTimeout(30000);
        clients.add(s);
        try {
          pool.execute(() -> handle(s));
        } catch (RejectedExecutionException e) {
          clients.remove(s);
          s.close();
        }
      } catch (IOException e) {
        if (!server.isClosed())
          Log.w("X8Web", "accept", e);
      }
    }
  }
  static String line(InputStream in) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    while (b.size() < 4096) {
      int c = in.read();
      if (c < 0)
        throw new EOFException();
      if (c == 10)
        return b.toString("ISO-8859-1").replaceFirst("\\r$", "");
      b.write(c);
    }
    throw new IOException("HTTP line too long");
  }
  private void handle(Socket s) {
    try (Socket socket = s) {
      InputStream in = new BufferedInputStream(socket.getInputStream(), 65536);
      OutputStream out = socket.getOutputStream();
      Resources language = languages.get("en");
      try {
        String[] first = line(in).split(" ");
        if (first.length != 3)
          throw new IOException(language.getString(R.string.bad_request));
        Map<String, String> headers = new HashMap<>();
        for (int i = 0;; i++) {
          String l = line(in);
          if (l.isEmpty())
            break;
          if (i >= 32)
            throw new IOException(language.getString(R.string.bad_request));
          int p = l.indexOf(':');
          if (p <= 0)
            throw new IOException(language.getString(R.string.bad_request));
          String k = l.substring(0, p).toLowerCase(Locale.ROOT);
          if (headers.put(k, l.substring(p + 1).trim()) != null)
            throw new IOException(language.getString(R.string.bad_request));
        }
        String preferred = headers.get("accept-language");
        if (preferred != null) {
          try {
            String tag = Locale.lookupTag(Locale.LanguageRange.parse(preferred), languages.keySet());
            language = languages.getOrDefault(tag, language);
          } catch (IllegalArgumentException ignored) {
            // A malformed preference header falls back to English.
          }
        }
        String path = first[1], method = first[0];
        if ("GET".equals(method) && "/".equals(path)) {
          reply(
              out, 200, "text/html; charset=utf-8", Cinema.readBytes(language.openRawResource(R.raw.remote)));
          return;
        }
        if ("GET".equals(method) && "/icon.webp".equals(path)) {
          reply(out, 200, "image/webp", icon);
          return;
        }
        if (!token.equals(headers.get("x-x8-key"))) {
          message(out, 403, language.getString(R.string.open_link));
          return;
        }
        if ("GET".equals(method) && "/state".equals(path)) {
          reply(out, 200, "application/json", actions.state(language).getBytes(StandardCharsets.UTF_8));
          return;
        }
        if (!"POST".equals(method) || headers.containsKey("transfer-encoding")) {
          message(out, 405, language.getString(R.string.method_invalid));
          return;
        }
        if (path.equals("/movie") || path.equals("/subtitle") || path.equals("/clear")) {
          if (!files.changing.compareAndSet(false, true)) {
            message(out, 409, language.getString(R.string.upload_busy));
            return;
          }
          try {
            if (path.equals("/clear")) {
              actions.beforeReplace();
              files.clear(language);
              actions.uploaded(false, "");
            } else {
              boolean sub = path.equals("/subtitle");
              long n = Long.parseLong(headers.getOrDefault("content-length", "-1"));
              String name = URLDecoder.decode(headers.getOrDefault("x-x8-name", ""), "UTF-8");
              files.receive(language, sub, n, in, actions::beforeReplace);
              actions.uploaded(sub, name);
            }
          } catch (Exception e) {
            if (!path.equals("/subtitle"))
              actions.replacementFailed();
            throw e;
          } finally {
            files.changing.set(false);
          }
        } else if (path.startsWith("/cmd/")) {
          String[] pair = path.substring(5).split("\\?", 2);
          actions.command(pair[0], pair.length == 2 ? URLDecoder.decode(pair[1], "UTF-8") : "", language);
        } else {
          message(out, 404, language.getString(R.string.not_found));
          return;
        }
        message(out, 200, "OK");
      } catch (Exception e) {
        message(out, 400, e.getMessage() == null ? language.getString(R.string.bad_request) : e.getMessage());
      }
    } catch (IOException ignored) {
    } finally {
      clients.remove(s);
    }
  }
  private static void message(OutputStream o, int status, String msg) throws IOException {
    reply(o, status, "text/plain; charset=utf-8", msg.getBytes(StandardCharsets.UTF_8));
  }
  private static void reply(OutputStream o, int code, String type, byte[] data) throws IOException {
    String h = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "Error")
        + ("\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: "
            + "nosniff\r\nReferrer-Policy: no-referrer\r\nContent-Type: ")
        + type + "\r\nContent-Length: " + data.length + "\r\n\r\n";
    o.write(h.getBytes(StandardCharsets.US_ASCII));
    o.write(data);
    o.flush();
  }
  public void close() {
    try {
      server.close();
    } catch (IOException ignored) {
    }
    for (Socket s : clients) try {
        s.close();
      } catch (IOException ignored) {
      }
    pool.shutdownNow();
  }
}
