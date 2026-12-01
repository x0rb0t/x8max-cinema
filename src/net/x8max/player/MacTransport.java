package net.x8max.player;

import android.content.res.Resources;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;

/** The native offer and its token are valid for one AirPlay control connection. */
final class MacTransport {
  private final NsdManager nsd;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final AirReceiver.Events events;
  private long owner;
  private int generation, advertisement;
  private volatile InetSocketAddress endpoint;
  private String token;
  int result;
  private boolean closed, busy;
  private NsdManager.DiscoveryListener discovery;

  MacTransport(NsdManager nsd, AirReceiver.Events events) {
    this.nsd = nsd;
    this.events = events;
  }

  void offer(long tag, byte[] raw, int scope, String id, String key) {
    main.post(() -> {
      if (closed)
        return;
      clear();
      owner = tag;
      token = key;
      final int epoch = generation;
      final InetAddress peer;
      try {
        peer = raw.length == 16 ? Inet6Address.getByAddress(null, raw, scope) : InetAddress.getByAddress(raw);
      } catch (UnknownHostException e) {
        return;
      }
      String wanted = id.replaceFirst("^0+(?!$)", "");
      discovery = new NsdManager.DiscoveryListener() {
        String match;
        boolean matches(String name) {
          String prefix = "iTunes_Ctrl_";
          return name.regionMatches(true, 0, prefix, 0, prefix.length())
              && wanted.equalsIgnoreCase(name.substring(prefix.length()).replaceFirst("^0+(?!$)", ""));
        }
        public void onDiscoveryStarted(String type) {}
        public void onDiscoveryStopped(String type) {}
        public void onStartDiscoveryFailed(String type, int error) {
          main.post(() -> {
            if (epoch == generation)
              clear();
          });
        }
        public void onStopDiscoveryFailed(String type, int error) {}
        public void onServiceFound(NsdServiceInfo info) {
          main.post(() -> {
            if (epoch != generation || !matches(info.getServiceName()))
              return;
            match = info.getServiceName();
            resolve(info, peer, epoch, ++advertisement, 0);
          });
        }
        public void onServiceLost(NsdServiceInfo info) {
          main.post(() -> {
            if (epoch == generation && info.getServiceName().equalsIgnoreCase(match)) {
              match = null;
              advertisement++;
              endpoint = null;
              events.transportChanged();
            }
          });
        }
      };
      try {
        nsd.discoverServices("_dacp._tcp.", NsdManager.PROTOCOL_DNS_SD, discovery);
      } catch (RuntimeException e) {
        clear();
      }
    });
  }
  private void resolve(NsdServiceInfo info, InetAddress peer, int epoch, int ad, int attempt) {
    if (epoch != generation || ad != advertisement)
      return;
    try {
      nsd.resolveService(info, new NsdManager.ResolveListener() {
        public void onResolveFailed(NsdServiceInfo service, int code) {
          if (attempt < 2)
            main.postDelayed(() -> resolve(info, peer, epoch, ad, attempt + 1), 750);
        }
        public void onServiceResolved(NsdServiceInfo resolved) {
          main.post(() -> {
            if (epoch != generation || ad != advertisement || resolved.getPort() < 1
                || resolved.getPort() > 65535)
              return;
            boolean same = Build.VERSION.SDK_INT >= 34 ? resolved.getHostAddresses().contains(peer)
                                                       : peer.equals(resolved.getHost());
            if (same) {
              endpoint = new InetSocketAddress(peer, resolved.getPort());
              events.transportChanged();
            }
          });
        }
      });
    } catch (RuntimeException ignored) {
    }
  }
  boolean available() {
    return endpoint != null;
  }
  void toggle(Resources language) {
    final InetSocketAddress target = endpoint;
    if (target == null)
      throw new IllegalStateException(language.getString(R.string.remote_unavailable));
    if (busy)
      return;
    busy = true;
    result = 0;
    final String key = token;
    final int epoch = generation;
    new Thread(() -> {
      boolean ok = false;
      try (Socket s = new Socket()) {
        s.connect(target, 1800);
        s.setSoTimeout(2000);
        if (endpoint != target)
          return;
        String host = target.getAddress().getHostAddress();
        if (target.getAddress() instanceof Inet6Address)
          host = "[" + host + "]";
        String request = "GET /ctrl-int/1/playpause HTTP/1.1\r\nHost: " + host + ":" + target.getPort()
            + "\r\nActive-Remote: " + key + "\r\nConnection: close\r\n\r\n";
        s.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
        ok = WebRemote.line(s.getInputStream()).matches("HTTP/1[.][01] 2[0-9]{2}( .*|)");
      } catch (IOException ignored) {
      } finally {
        final boolean accepted = ok;
        main.post(() -> {
          if (epoch == generation) {
            busy = false;
            result = accepted ? R.string.remote_sent : R.string.remote_failed;
            events.transportNotice(result);
          }
        });
      }
    }, "X8-DACP").start();
  }
  void end(long tag) {
    main.post(() -> {
      if (owner == tag)
        clear();
    });
  }
  void close() {
    closed = true;
    clear();
  }
  private void clear() {
    generation++;
    owner = 0;
    endpoint = null;
    token = null;
    busy = false;
    result = 0;
    if (discovery != null) {
      try {
        nsd.stopServiceDiscovery(discovery);
      } catch (RuntimeException ignored) {
      }
      discovery = null;
    }
    events.transportChanged();
  }
}
