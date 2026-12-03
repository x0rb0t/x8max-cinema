package net.x8max.player;

import android.app.*;
import android.content.*;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import androidx.media3.common.*;
import androidx.media3.common.text.*;
import com.google.zxing.*;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class Cinema extends Activity implements WebRemote.Actions {
  private static final int PAPER = 0xfff5f4e9, MUTED = 0xffa4b7b2, GOLD = 0xffffbe60, DARK = 0xff101f21,
                           PANEL = 0xff1a3031;
  private final Handler main = new Handler(Looper.getMainLooper());
  private FrameLayout root, stage;
  private SurfaceView surface;
  private TextureView texture;
  private Surface mediaSurface;
  private boolean fullscreenProfile;
  private Button frameButton, remotePlayButton, muteButton;
  private SeekBar volumeSlider;
  private TextView volumeLabel;
  private PlaybackVolume airVolume, filmVolume;
  private int consumedSelectKey = KeyEvent.KEYCODE_UNKNOWN;
  private TextView status, captions, address, feedback;
  private int feedbackVersion;
  private final Runnable fadeFeedback = () -> {
    final int version = feedbackVersion;
    final TextView view = feedback;
    if (view == null)
      return;
    view.animate()
        .alpha(0f)
        .translationY(-d(3))
        .setDuration(180)
        .withEndAction(() -> {
          if (version == feedbackVersion && feedback == view)
            view.setVisibility(View.INVISIBLE);
        })
        .start();
  };
  private static final int[] BUFFER_OPTIONS = {0, 60, 120, 240, 360, 500, 1000, 2000, 3000, 5000};
  private ImageView qr, bitmapCue;
  private LinearLayout controls;
  private Button playButton;
  private Library files;
  private SharedPreferences prefs;
  private WebRemote web;
  private ConnectivityManager network;
  private ConnectivityManager.NetworkCallback watch;
  private byte[] icon;
  private Film film;
  private AirReceiver air;
  private int messageId;
  private Object[] messageArgs = {};
  private String mode = "home", url = "", scale;
  private int zoom, offset, buffer, sw = 16, sh = 9, ax, ay, aw = 16, ah = 9;
  private volatile int generation;
  private float pixelRatio = 1;
  private boolean replacing, visible;
  private long position;
  private boolean desiredPlay = true;
  private final Runnable hideControls = () -> {
    if (controls != null && ((mode.equals("air") && air != null) || (film != null && film.player.isPlaying())))
      controls.setVisibility(View.GONE);
  };
  @Override
  public void onCreate(Bundle b) {
    super.onCreate(b);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    immersive();
    prefs = getSharedPreferences("cinema", 0);
    Runnable volumeChanged = () -> main.post(this::refreshVolume);
    airVolume = new PlaybackVolume(getSharedPreferences("receiver", 0), volumeChanged);
    filmVolume = new PlaybackVolume(getSharedPreferences("film-volume", 0), volumeChanged);
    fullscreenProfile = prefs.getBoolean("fullscreenProfile", false);
    scale = prefs.getString("airScale", "fit");
    zoom = prefs.getInt("airZoom", 100);
    offset = prefs.getInt("offset", 0);
    buffer = prefs.getInt("playoutBuffer", 500);
    position = prefs.getLong("position", 0);
    try {
      files = new Library(new File(getFilesDir(), "library"), getResources());
      // Serve the original WebP that the launcher also uses.
      //noinspection ResourceType
      icon = readBytes(getResources().openRawResource(R.drawable.projector_icon));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    root = new FrameLayout(this);
    setContentView(root);
    home();
    network = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
    watch = new ConnectivityManager.NetworkCallback() {
      @Override
      public void onLinkPropertiesChanged(Network n, LinkProperties p) {
        main.post(Cinema.this::refreshWeb);
      }
      @Override
      public void onLost(Network n) {
        main.post(Cinema.this::refreshWeb);
      }
    };
    network.registerDefaultNetworkCallback(watch);
    refreshWeb();
  }
  static byte[] readBytes(InputStream source) throws IOException {
    try (InputStream in = source; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      byte[] block = new byte[8192];
      int n;
      while ((n = in.read(block)) != -1) out.write(block, 0, n);
      return out.toByteArray();
    }
  }
  private final Runnable retryWeb = this::refreshWeb;
  private int webBackoff = 1000;
  private void refreshWeb() {
    main.removeCallbacks(retryWeb);
    if (isDestroyed() || isFinishing())
      return;
    LinkProperties p = network.getLinkProperties(network.getActiveNetwork());
    InetAddress local = null;
    if (p != null)
      for (LinkAddress a : p.getLinkAddresses())
        if (a.getAddress() instanceof Inet4Address && !a.getAddress().isLoopbackAddress()) {
          local = a.getAddress();
          break;
        }
    if (web != null && web.server.getInetAddress().equals(local))
      return;
    if (web != null) {
      web.close();
      web = null;
    }
    url = "";
    if (local != null)
      try {
        web = new WebRemote(this, local, icon, files, this, prefs);
        url = web.address();
        webBackoff = 1000;
      } catch (IOException e) {
        android.util.Log.w("X8Web", "Retrying bind", e);
        main.postDelayed(retryWeb, webBackoff);
        webBackoff = Math.min(30000, webBackoff * 2);
      }
    updateQr();
  }
  @Override
  protected void onStart() {
    super.onStart();
    visible = true;
    ensureReceiver();
    startMedia();
  }
  @Override
  protected void onStop() {
    visible = false;
    releaseMedia();
    super.onStop();
  }
  @Override
  protected void onDestroy() {
    main.removeCallbacksAndMessages(null);
    if (network != null && watch != null)
      network.unregisterNetworkCallback(watch);
    if (web != null)
      web.close();
    releaseMedia();
    receiverGeneration++;
    if (air != null) { air.close(); air = null; }
    super.onDestroy();
  }
  @Override
  public void onWindowFocusChanged(boolean focus) {
    super.onWindowFocusChanged(focus);
    if (focus)
      immersive();
  }
  private void immersive() {
    getWindow().getDecorView().setSystemUiVisibility(5894);
  }
  private int d(float n) {
    return Math.round(getResources().getDisplayMetrics().density * n);
  }
  private GradientDrawable box(int color, int border, int radius) {
    GradientDrawable g = new GradientDrawable();
    g.setColor(color);
    g.setCornerRadius(d(radius));
    if (border != 0)
      g.setStroke(d(2), border);
    return g;
  }
  private TextView text(String value, float size, int color) {
    TextView t = new TextView(this);
    t.setText(value);
    t.setTextSize(size);
    t.setTextColor(color);
    t.setIncludeFontPadding(false);
    return t;
  }
  private Button button(String label, Runnable action) {
    Button b = new Button(this);
    b.setText(label);
    b.setAllCaps(false);
    b.setTextSize(17);
    b.setGravity(Gravity.CENTER);
    b.setMinHeight(0);
    b.setMinimumHeight(0);
    b.setMinimumWidth(0);
    b.setMinWidth(0);
    b.setPadding(d(12), d(5), d(12), d(5));
    b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    b.setFocusable(true);
    int[][] states = {{android.R.attr.state_focused}, {android.R.attr.state_pressed}, {}};
    StateListDrawable bg = new StateListDrawable();
    bg.addState(states[0], box(GOLD, 0xffffe0a0, 10));
    bg.addState(states[1], box(GOLD, 0, 10));
    bg.addState(states[2], box(PANEL, 0, 10));
    b.setStateListAnimator(null);
    b.setBackground(bg);
    b.setTextColor(new ColorStateList(states, new int[] {DARK, DARK, PAPER}));
    b.setOnClickListener(v -> action.run());
    return b;
  }
  private LinearLayout column() {
    LinearLayout l = new LinearLayout(this);
    l.setOrientation(LinearLayout.VERTICAL);
    return l;
  }
  private void row(LinearLayout l, View v, int h) {
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, d(h));
    p.bottomMargin = d(6);
    l.addView(v, p);
  }
  private void home() {
    root.removeAllViews();
    qr = null;
    address = null;
    root.setBackground(new GradientDrawable(
        GradientDrawable.Orientation.TL_BR, new int[] {0xff1b3234, 0xff0d191b, 0xff172726}));
    LinearLayout wrap = new LinearLayout(this);
    wrap.setGravity(Gravity.CENTER);
    wrap.setPadding(d(28), d(12), d(28), d(12));
    root.addView(wrap, new FrameLayout.LayoutParams(-1, -1));
    LinearLayout menu = column();
    menu.setGravity(Gravity.CENTER_VERTICAL);
    menu.setPadding(0, 0, d(26), 0);
    wrap.addView(menu, new LinearLayout.LayoutParams(0, -1, 1.08f));
    TextView title = text("X8Max Cinema", 31, PAPER);
    title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    row(menu, title, 46);
    Button first = button("AirPlay", () -> switchMode("air"));
    row(menu, first, 45);
    row(menu, button(getString(R.string.movie), () -> switchMode("film")), 45);
    row(menu, button(getString(R.string.settings), () -> switchMode("settings")), 45);
    Button exit = button(getString(R.string.exit), this::finish);
    exit.setTextSize(14);
    row(menu, exit, 32);
    LinearLayout link = column();
    link.setGravity(Gravity.CENTER);
    link.setBackground(box(0xff203334, 0, 18));
    link.setPadding(d(12), d(10), d(12), d(10));
    wrap.addView(link, new LinearLayout.LayoutParams(0, -2, 1));
    TextView head = text(getString(R.string.upload_movie), 19, PAPER);
    link.addView(head);
    qr = new ImageView(this);
    qr.setContentDescription(getString(R.string.qr_description));
    int size = Math.max(100, Math.min(218, (int) (getResources().getConfiguration().screenHeightDp * .47)));
    LinearLayout.LayoutParams q = new LinearLayout.LayoutParams(d(size), d(size));
    q.topMargin = d(8);
    q.bottomMargin = d(8);
    link.addView(qr, q);
    address = text("", 15, PAPER);
    address.setGravity(Gravity.CENTER);
    address.setTypeface(Typeface.MONOSPACE);
    link.addView(address, new LinearLayout.LayoutParams(-1, -2));
    updateQr();
    first.requestFocus();
  }
  private void updateQr() {
    if (qr == null)
      return;
    renderQr(qr, address);
  }
  private void renderQr(ImageView qr, TextView address) {
    address.setText(url.isEmpty() ? getString(R.string.connect_network) : url);
    if (url.isEmpty()) {
      qr.setImageDrawable(null);
      return;
    }
    try {
      BitMatrix m = new QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 300, 300);
      int[] pixels = new int[300 * 300];
      for (int y = 0; y < 300; y++)
        for (int x = 0; x < 300; x++) pixels[y * 300 + x] = m.get(x, y) ? 0xff102323 : 0xfffafaf2;
      qr.setImageBitmap(Bitmap.createBitmap(pixels, 300, 300, Bitmap.Config.ARGB_8888));
    } catch (WriterException e) {
      qr.setImageDrawable(null);
    }
  }
  private void switchMode(String next) {
    if (!Arrays.asList("home", "film", "air", "settings").contains(next))
      throw new IllegalArgumentException(getString(R.string.bad_request));
    if (mode.equals(next))
      return;
    if (volumeDialog != null)
      volumeDialog.dismiss();
    releaseMedia();
    mode = next;
    if (next.equals("air") || next.equals("film") || next.equals("settings")) {
      String profile = next.equals("film") ? "film" : "air";
      scale = prefs.getString(profile + "Scale", "fit");
      zoom = prefs.getInt(profile + "Zoom", 100);
    }
    texture = null;
    mediaSurface = null;
    qr = null;
    address = null;
    surface = null;
    controls = null;
    status = null;
    stage = null;
    playButton = null;
    frameButton = null;
    remotePlayButton = null;
    feedback = null;
    root.removeAllViews();
    messageId = 0;
    messageArgs = new Object[0];
    resetShape();
    if (next.equals("home"))
      home();
    else if (next.equals("settings"))
      settings();
    else
      videoScreen();
  }
  private void resetShape() {
    sw = aw = 16;
    sh = ah = 9;
    ax = ay = 0;
    pixelRatio = 1;
  }
  private void releaseFilm() {
    if (film != null) {
      position = Math.max(0, film.player.getCurrentPosition());
      desiredPlay = film.player.getPlayWhenReady();
      Film old = film;
      film = null;
      filmVolume.attach(null);
      old.player.release();
      prefs.edit().putLong("position", position).apply();
    }
  }
  private void releaseMedia() {
    generation++;
    feedbackVersion++;
    main.removeCallbacks(fadeFeedback);
    if (feedback != null) {
      feedback.animate().cancel();
      feedback.setVisibility(View.INVISIBLE);
    }
    main.removeCallbacks(hideControls);
    releaseFilm();
    if (air != null) air.setSurface(null);
  }
  private void videoScreen() {
    stage = new FrameLayout(this);
    stage.setClipChildren(true);
    stage.setBackgroundColor(0xff000000);
    root.addView(stage, new FrameLayout.LayoutParams(-1, -1));
    SurfaceView view = mode.equals("film") ? new SurfaceView(this) : null;
    if (view != null) {
      surface = view;
      stage.addView(view, new FrameLayout.LayoutParams(-1, -1));
    } else {
      TextureView tx = new TextureView(this);
      texture = tx;
      stage.addView(tx, new FrameLayout.LayoutParams(-1, -1));
      tx.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
        private Surface owned;
        public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture st, int w, int h) {
          if (texture != tx)
            return;
          owned = new Surface(st);
          mediaSurface = owned;
          startMedia();
        }
        public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture st, int w, int h) {
          layoutVideo();
        }
        public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture st) {
          if (texture == tx) {
            releaseMedia();
            mediaSurface = null;
          }
          if (owned != null) {
            owned.release();
            owned = null;
          }
          return true;
        }
        public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture st) {}
      });
    }
    stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
      if (r - l != or - ol || b - t != ob - ot)
        layoutVideo();
    });
    bitmapCue = new ImageView(this);
    stage.addView(bitmapCue, new FrameLayout.LayoutParams(-1, -1));
    captions = text("", 21, 0xffffffff);
    captions.setGravity(Gravity.CENTER);
    captions.setShadowLayer(4, 1, 1, 0xff000000);
    FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
    cp.bottomMargin = d(24);
    stage.addView(captions, cp);
    status = text("", 20, PAPER);
    status.setPadding(d(15), d(8), d(15), d(8));
    status.setGravity(Gravity.CENTER);
    stage.addView(status, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
    banner(mode.equals("air") ? R.string.air_wait : R.string.upload_via_remote);
    controls = new LinearLayout(this);
    controls.setGravity(Gravity.CENTER);
    controls.setPadding(d(6), d(5), d(6), d(5));
    controls.setBackgroundColor(0xe4152526);
    stage.addView(controls, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
    controls.setVisibility(View.GONE);
    addControl(getString(R.string.menu), () -> switchMode("home"));
    if (mode.equals("film")) {
      addControl("−10 " + getString(R.string.unit_seconds), () -> seekBy(-10000));
      playButton = addControl(getString(R.string.pause), this::toggle);
      addControl("+10 " + getString(R.string.unit_seconds), () -> seekBy(10000));
      addControl(getString(R.string.track), () -> tracksDialog(C.TRACK_TYPE_AUDIO));
      addControl(getString(R.string.subtitles), () -> tracksDialog(C.TRACK_TYPE_TEXT));
    } else {
      remotePlayButton = addControl(getString(R.string.play_pause), this::transportFromRemote);
      remotePlayButton.setEnabled(air != null && air.remote.available());
      frameButton = addControl(profileLabel(), () -> setProfile(!fullscreenProfile));
      addControl("▼ " + getString(R.string.buffer), this::cycleBuffer);
      addControl(getString(R.string.scale), this::scaleDialog);
      feedback = text("", 20, PAPER);
      feedback.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
      feedback.setGravity(Gravity.CENTER);
      feedback.setMinWidth(d(250));
      feedback.setPadding(d(20), d(10), d(20), d(10));
      feedback.setBackground(box(0xff102323, GOLD, 14));
      feedback.setVisibility(View.INVISIBLE);
      feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
      FrameLayout.LayoutParams badge =
          new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
      badge.topMargin = d(17);
      stage.addView(feedback, badge);
      addControl(getString(R.string.web_remote), this::linkDialog);
    }
    addControl(getString(R.string.volume), this::openVolume);
    refreshVolume();
    stage.setOnClickListener(v -> showControls());
    if (view != null)
      view.getHolder().addCallback(new SurfaceHolder.Callback() {
        public void surfaceCreated(SurfaceHolder h) {
          if (surface == view) {
            mediaSurface = h.getSurface();
            startMedia();
          }
        }
        public void surfaceChanged(SurfaceHolder h, int fmt, int w, int ht) {}
        public void surfaceDestroyed(SurfaceHolder h) {
          if (surface == view) {
            releaseMedia();
            mediaSurface = null;
          }
        }
      });
  }
  private Button addControl(String s, Runnable run) {
    Button b = button(s, () -> {
      run.run();
      main.removeCallbacks(hideControls);
      main.postDelayed(hideControls, 5000);
    });
    b.setTextSize(14);
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, d(38));
    p.rightMargin = d(4);
    controls.addView(b, p);
    return b;
  }
  private void showControls() {
    if (controls != null) {
      controls.setVisibility(View.VISIBLE);
      (playButton != null ? playButton : controls.getChildAt(0)).requestFocus();
      main.removeCallbacks(hideControls);
      main.postDelayed(hideControls, 5000);
    }
  }
  @Override
  public boolean dispatchKeyEvent(KeyEvent e) {
    int key = e.getKeyCode();
    boolean select = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
        || key == KeyEvent.KEYCODE_NUMPAD_ENTER;
    if (select && key == consumedSelectKey) {
      if (e.getAction() == KeyEvent.ACTION_UP)
        consumedSelectKey = KeyEvent.KEYCODE_UNKNOWN;
      return true;
    }
    if (select && e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0 && controls != null
        && controls.getVisibility() != View.VISIBLE) {
      consumedSelectKey = key;
      transportFromRemote();
      return true;
    }
    return super.dispatchKeyEvent(e);
  }
  private void transportFromRemote() {
    if (mode.equals("air")) {
      if (air != null && air.remote.available())
        air.remote.toggle(getResources());
      else {
        showControls();
        showFeedback(getString(R.string.no_play_pause));
      }
    } else if (film != null)
      toggle();
    else
      showControls();
  }
  @Override
  public boolean onKeyDown(int key, KeyEvent e) {
    if (mode.equals("air") && (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN)
        && controls != null && controls.getVisibility() != View.VISIBLE) {
      if (e.getRepeatCount() == 0) {
        if (key == KeyEvent.KEYCODE_DPAD_UP)
          setProfile(!fullscreenProfile);
        else
          cycleBuffer();
      }
      return true;
    }
    if ((mode.equals("air") || mode.equals("film")) && controls != null
        && controls.getVisibility() != View.VISIBLE
        && (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
            || (key >= KeyEvent.KEYCODE_DPAD_UP && key <= KeyEvent.KEYCODE_DPAD_RIGHT))) {
      showControls();
      return true;
    }
    if (key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && controls != null) {
      if (e.getRepeatCount() == 0)
        transportFromRemote();
      return true;
    }
    if (controls != null && controls.getVisibility() == View.VISIBLE) {
      main.removeCallbacks(hideControls);
      main.postDelayed(hideControls, 5000);
    }
    return super.onKeyDown(key, e);
  }
  @Override
  public void onBackPressed() {
    if (!mode.equals("home"))
      switchMode("home");
    else
      super.onBackPressed();
  }
  private void banner(int id, Object... args) {
    messageId = id;
    messageArgs = args;
    String s = id == 0 ? "" : getString(id, args);
    if (status != null) {
      status.setText(s);
      status.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
    }
  }
  private void layoutVideo() {
    if (stage == null || (surface == null && texture == null) || stage.getWidth() == 0 || aw < 1 || ah < 1)
      return;
    float w = stage.getWidth(), h = stage.getHeight();
    float left = ax, top = ay, activeWidth = aw, activeHeight = ah;
    if (texture != null && fullscreenProfile && aw == sw && ah == sh) {
      // Measured on this Mac with the fullscreen movie. The active picture is lower than the raster center.
      left = sw * 0.10f;
      top = sh / 6f;
      activeWidth = sw * 0.8f;
      activeHeight = sh * 0.8f;
    }
    float factor = scale.equals("fill") ? Math.max(w / (activeWidth * pixelRatio), h / activeHeight)
                                        : Math.min(w / (activeWidth * pixelRatio), h / activeHeight);
    if (scale.equals("zoom"))
      factor *= zoom / 100f;
    int width = Math.max(1, Math.round(sw * pixelRatio * factor)),
        height = Math.max(1, Math.round(sh * factor));
    int x = Math.round((w - activeWidth * pixelRatio * factor) / 2 - left * pixelRatio * factor),
        y = Math.round((h - activeHeight * factor) / 2 - top * factor);
    if (texture != null) {
      texture.setPivotX(0);
      texture.setPivotY(0);
      texture.setScaleX(width / w);
      texture.setScaleY(height / h);
      texture.setTranslationX(x);
      texture.setTranslationY(y);
    } else {
      FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(width, height, Gravity.TOP | Gravity.LEFT);
      p.leftMargin = x;
      p.topMargin = y;
      surface.setLayoutParams(p);
    }
  }
  private int receiverGeneration, startBackoff = 1000;
  private final Runnable retryReceiver = this::ensureReceiver;
  private void ensureReceiver() {
    if (air != null || !visible || isFinishing() || isDestroyed())
      return;
    main.removeCallbacks(retryReceiver);
    int owner = ++receiverGeneration;
    try {
      air = new AirReceiver(this, new AirReceiver.Events() {
        public void transportChanged() {
          if (owner == receiverGeneration && mode.equals("air") && remotePlayButton != null)
            remotePlayButton.setEnabled(air != null && air.remote.available());
        }
        public void transportNotice(int id) {
          if (owner == receiverGeneration && mode.equals("air"))
            showFeedback(getString(id));
        }
        public void shape(int w, int h, int x, int y, int activeW, int activeH) {
          final int epoch = generation;
          main.post(() -> {
            if (owner != receiverGeneration || epoch != generation || !mode.equals("air"))
              return;
            sw = aw = w;
            sh = ah = h;
            ax = ay = 0;
            if ((x > 0 || y > 0) && x + activeW <= w && y + activeH <= h) {
              ax = x;
              ay = y;
              aw = activeW;
              ah = activeH;
            }
            layoutVideo();
          });
        }
        public void notice(int id, Object... args) {
          final int epoch = generation;
          main.post(() -> {
            if (owner == receiverGeneration && epoch == generation && mode.equals("air"))
              banner(id, args);
          });
        }
      }, offset, buffer, airVolume);
      startBackoff = 1000;
      if (mode.equals("air") && mediaSurface != null && mediaSurface.isValid())
        air.setSurface(mediaSurface);
    } catch (RuntimeException | UnsatisfiedLinkError e) {
      android.util.Log.w("X8Cinema", "AirPlay listener startup", e);
      if (mode.equals("air"))
        banner(R.string.receiver_error);
      main.postDelayed(retryReceiver, startBackoff);
      startBackoff = Math.min(30000, startBackoff * 2);
    }
  }
  private void startMedia() {
    if (!visible || mediaSurface == null || !mediaSurface.isValid())
      return;
    final int epoch = generation;
    try {
      if (mode.equals("air")) {
        if (air != null) {
          air.setSurface(mediaSurface);
          if (remotePlayButton != null) remotePlayButton.setEnabled(air.remote.available());
        }
      } else if (mode.equals("film") && film == null && !replacing && files.movie.isFile()) {
        film = new Film(this, files, prefs, mediaSurface, new Player.Listener() {
          public void onVideoSizeChanged(VideoSize s) {
            if (film == null || epoch != generation || s.width <= 0 || s.height <= 0)
              return;
            sw = aw = s.width;
            sh = ah = s.height;
            ax = ay = 0;
            pixelRatio = s.pixelWidthHeightRatio;
            layoutVideo();
          }
          public void onCues(CueGroup group) {
            if (film == null || epoch != generation)
              return;
            StringBuilder t = new StringBuilder();
            Bitmap bm = null;
            for (Cue c : group.cues) {
              if (c.text != null) {
                if (t.length() > 0)
                  t.append("\n");
                t.append(c.text);
              }
              if (c.bitmap != null)
                bm = c.bitmap;
            }
            captions.setText(t);
            bitmapCue.setImageBitmap(bm);
          }
          public void onPlaybackStateChanged(int state) {
            if (film != null && epoch == generation) {
              if (state == Player.STATE_READY)
                banner(0);
              else if (state == Player.STATE_ENDED) {
                banner(R.string.film_ended);
                showControls();
              }
            }
          }
          public void onEvents(Player player, Player.Events events) {
            if (film != null && film.player == player && playButton != null
                && events.containsAny(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED))
              playButton.setText(film.pauseOnToggle() ? R.string.pause : R.string.play);
          }
          public void onPlayerError(PlaybackException e) {
            if (film != null && epoch == generation) {
              banner(R.string.playback_error, e.getErrorCodeName());
              showControls();
            }
          }
        }, offset);
        filmVolume.attach(film.player::setVolume);
        banner(R.string.opening_movie);
        film.load(position, desiredPlay);
      }
    } catch (RuntimeException | UnsatisfiedLinkError e) {
      if (mode.equals("film")) {
        if (film != null) {
          Film failed = film;
          film = null;
          filmVolume.attach(null);
          failed.player.release();
        }
        playButton.setText(R.string.play);
        showControls();
      }
      banner(R.string.start_error, e.getMessage());
      android.util.Log.e("X8Cinema", "media", e);
    }
  }
  private void toggle() {
    if (film != null && film.pauseOnToggle())
      film.player.pause();
    else
      playFilm();
  }
  private void playFilm() {
    if (film != null)
      film.play();
    else if (mode.equals("film") && files.movie.isFile()) {
      desiredPlay = true;
      startMedia();
    }
  }
  private void seekBy(long diff) {
    if (film != null)
      film.player.seekTo(Math.max(0, film.player.getCurrentPosition() + diff));
  }
  private void tracksDialog(int type) {
    if (film == null)
      return;
    Film shownFilm = film;
    try {
      JSONArray a = film.tracks(getResources(), type);
      List<String> labels = new ArrayList<>(), ids = new ArrayList<>();
      int selected = -1;
      if (type == C.TRACK_TYPE_TEXT) {
        labels.add(getString(R.string.off));
        ids.add("off");
        selected = 0;
      }
      for (int i = 0; i < a.length(); i++) {
        JSONObject t = a.getJSONObject(i);
        if (t.getBoolean("selected"))
          selected = labels.size();
        labels.add(t.getString("title"));
        ids.add(t.getString("id"));
      }
      new AlertDialog.Builder(this)
          .setTitle(
              type == C.TRACK_TYPE_TEXT ? getString(R.string.subtitles) : getString(R.string.audio_track))
          .setSingleChoiceItems(labels.toArray(new String[0]), selected,
              (dlg, i) -> {
                if (film == shownFilm) {
                  try {
                    shownFilm.select(getResources(), type, ids.get(i));
                  } catch (IllegalArgumentException e) {
                    Toast.makeText(this, R.string.track_unavailable, Toast.LENGTH_SHORT).show();
                  }
                }
                dlg.dismiss();
              })
          .show();
    } catch (JSONException e) {
      banner(R.string.detail, e.toString());
    }
  }
  private AlertDialog volumeDialog;
  private PlaybackVolume currentVolume() {
    return mode.equals("film") ? filmVolume : airVolume;
  }
  private void refreshVolume() {
    int percent = currentVolume().percent();
    if (volumeSlider != null && volumeSlider.getProgress() != percent)
      volumeSlider.setProgress(percent);
    if (volumeLabel != null)
      volumeLabel.setText(
          percent == 0 ? getString(R.string.muted) : getString(R.string.volume) + " · " + percent + "%");
    if (muteButton != null)
      muteButton.setText(percent == 0 ? getString(R.string.unmute) : getString(R.string.mute));
  }
  private void openVolume() {
    LinearLayout l = column();
    l.setPadding(d(22), d(14), d(22), d(8));
    volumeLabel = text("", 20, PAPER);
    l.addView(volumeLabel);
    volumeSlider = new SeekBar(this);
    volumeSlider.setFocusableInTouchMode(true);
    volumeSlider.setContentDescription(getString(R.string.volume));
    volumeSlider.setMax(100);
    volumeSlider.setKeyProgressIncrement(5);
    l.addView(volumeSlider, new LinearLayout.LayoutParams(-1, d(48)));
    volumeSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar bar, int percent, boolean user) {
        if (user)
          currentVolume().setPercent(percent);
      }
      public void onStartTrackingTouch(SeekBar bar) {}
      public void onStopTrackingTouch(SeekBar bar) {}
    });
    muteButton = button("", () -> {
      PlaybackVolume v = currentVolume();
      v.mute(v.percent() > 0);
    });
    l.addView(muteButton);
    refreshVolume();
    volumeDialog =
        new AlertDialog.Builder(this).setView(l).setPositiveButton(getString(R.string.close), null).create();
    volumeDialog.setOnDismissListener(dialog -> {
      volumeSlider = null;
      volumeLabel = null;
      muteButton = null;
      volumeDialog = null;
    });
    volumeDialog.show();
    volumeSlider.requestFocus();
  }
  private String profileLabel() {
    return fullscreenProfile ? "▲ " + getString(R.string.fullscreen) : "▲ " + getString(R.string.window);
  }
  private void setProfile(boolean full) {
    fullscreenProfile = full;
    prefs.edit()
        .putBoolean("fullscreenProfile", full)
        .putString("airScale", "fit")
        .putInt("airZoom", 100)
        .apply();
    if (!mode.equals("film")) {
      scale = "fit";
      zoom = 100;
    }
    layoutVideo();
    if (frameButton != null)
      frameButton.setText(profileLabel());
    if (mode.equals("settings"))
      settings();
    if (mode.equals("air"))
      showFeedback(full ? "▲ " + getString(R.string.fullscreen) + " · 125%"
                        : "▲ " + getString(R.string.window) + " · 100%");
  }
  private void showFeedback(String value) {
    if (feedback == null || !mode.equals("air"))
      return;
    feedbackVersion++;
    main.removeCallbacks(fadeFeedback);
    feedback.animate().cancel();
    if (feedback.getVisibility() != View.VISIBLE) {
      feedback.setAlpha(0f);
      feedback.setTranslationY(-d(4));
      feedback.setVisibility(View.VISIBLE);
    }
    feedback.setText(value);
    feedback.animate().alpha(1f).translationY(0f).setDuration(140).start();
    main.postDelayed(fadeFeedback, 1050);
  }
  private String bufferLabel(int ms) {
    switch (ms) {
      case 60:
        return getString(R.string.reaction) + " · 60 " + getString(R.string.unit_ms);
      case 500:
        return getString(R.string.balanced) + " · 500 " + getString(R.string.unit_ms);
      case 3000:
        return getString(R.string.smooth) + " · 3 " + getString(R.string.unit_seconds);
      default:
        return ms >= 1000 && ms % 1000 == 0 ? (ms / 1000) + " " + getString(R.string.unit_seconds)
                                            : ms + " " + getString(R.string.unit_ms);
    }
  }
  private void cycleBuffer() {
    int next = buffer < 60 ? 60 : buffer < 500 ? 500 : buffer < 3000 ? 3000 : 60;
    setting("buffer", Integer.toString(next));
  }
  private void bufferDialog() {
    String[] labels = new String[BUFFER_OPTIONS.length];
    int selected = -1;
    for (int i = 0; i < labels.length; i++) {
      labels[i] = bufferLabel(BUFFER_OPTIONS[i]);
      if (BUFFER_OPTIONS[i] == buffer)
        selected = i;
    }
    new AlertDialog.Builder(this)
        .setTitle(getString(R.string.air_buffer))
        .setSingleChoiceItems(labels, selected,
            (dialog, i) -> {
              setting("buffer", Integer.toString(BUFFER_OPTIONS[i]));
              dialog.dismiss();
            })
        .show();
  }
  private void linkDialog() {
    LinearLayout link = column();
    link.setGravity(Gravity.CENTER);
    link.setPadding(d(12), d(8), d(12), d(8));
    ImageView im = new ImageView(this);
    link.addView(im, new LinearLayout.LayoutParams(d(174), d(174)));
    TextView label = text("", 16, PAPER);
    label.setGravity(Gravity.CENTER);
    link.addView(label);
    renderQr(im, label);
    if (web != null) {
      TextView code = text(getString(R.string.pair_code, web.token), 15, MUTED);
      link.addView(code);
    }
    new AlertDialog.Builder(this)
        .setTitle(getString(R.string.web_remote))
        .setView(link)
        .setPositiveButton(getString(R.string.close), null)
        .show();
  }
  private void scaleDialog() {
    new AlertDialog.Builder(this)
        .setItems(new String[] {getString(R.string.fit), getString(R.string.fill),
                      getString(R.string.zoom_in), getString(R.string.zoom_out), getString(R.string.reset)},
            (dlg, i) -> {
              if (i == 2 || i == 3)
                setting("zoom", Integer.toString(zoom + (i == 2 ? 10 : -10)));
              else
                setting("scale", i == 1 ? "fill" : "fit");
            })
        .show();
  }
  private String scaleTitle() {
    return scale.equals("fit") ? getString(R.string.fit)
        : scale.equals("fill") ? getString(R.string.fill)
                               : zoom + "%";
  }
  private void settings() {
    root.removeAllViews();
    root.setBackgroundColor(DARK);
    ScrollView scroll = new ScrollView(this);
    root.addView(scroll);
    LinearLayout l = column();
    l.setPadding(d(40), d(14), d(40), d(14));
    scroll.addView(l);
    row(l, text(getString(R.string.settings), 27, PAPER), 36);
    Button scaleBtn = button(getString(R.string.picture) + " · " + scaleTitle(), this::scaleDialog);
    row(l, scaleBtn, 42);
    row(l, button(profileLabel() + "   ·   AirPlay", () -> setProfile(!fullscreenProfile)), 40);
    row(l, button(getString(R.string.remote_code), this::linkDialog), 40);
    LinearLayout timing = new LinearLayout(this);
    l.addView(timing);
    Button less = button("−25 " + getString(R.string.unit_ms), () -> setting("offset", "" + (offset - 25))),
           more = button("+25 " + getString(R.string.unit_ms), () -> setting("offset", "" + (offset + 25)));
    timing.addView(less);
    TextView value =
        text(getString(R.string.video_offset) + " " + offset + " " + getString(R.string.unit_ms), 16, PAPER);
    value.setGravity(Gravity.CENTER);
    timing.addView(value, new LinearLayout.LayoutParams(0, -1, 1));
    timing.addView(more);
    TextView hint = text(getString(R.string.offset_hint), 14, MUTED);
    hint.setGravity(Gravity.CENTER);
    row(l, hint, 36);
    row(l, button(getString(R.string.air_buffer) + " · " + bufferLabel(buffer), this::bufferDialog), 42);
    row(l, button(getString(R.string.main_menu), () -> switchMode("home")), 40);
    scaleBtn.requestFocus();
  }
  private static int clamp(String v, int low, int high) {
    return Math.max(low, Math.min(high, Integer.parseInt(v)));
  }
  private void setting(String key, String value) {
    switch (key) {
      case "scale":
        if (!Arrays.asList("fit", "fill", "zoom").contains(value))
          throw new IllegalArgumentException(getString(R.string.scale));
        scale = value;
        if (value.equals("fit"))
          zoom = 100;
        break;
      case "zoom":
        zoom = clamp(value, 50, 250);
        scale = "zoom";
        break;
      case "offset":
        offset = clamp(value, -500, 500);
        break;
      case "buffer":
        buffer = clamp(value, 0, 5000);
        showFeedback("▼  " + bufferLabel(buffer));
        break;
      default:
        throw new IllegalArgumentException(getString(R.string.bad_request));
    }
    String profile = mode.equals("film") ? "film" : "air";
    prefs.edit()
        .putString(profile + "Scale", scale)
        .putInt(profile + "Zoom", zoom)
        .putInt("offset", offset)
        .putInt("playoutBuffer", buffer)
        .apply();
    if (film != null)
      film.offsetMs = offset;
    if (air != null)
      air.setTiming(offset, buffer);
    layoutVideo();
    if (mode.equals("settings"))
      settings();
  }
  private <T> T onMain(Callable<T> action) throws Exception {
    if (Looper.myLooper() == Looper.getMainLooper())
      return action.call();
    FutureTask<T> f = new FutureTask<>(action);
    main.post(f);
    try {
      return f.get(8, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      throw new IllegalArgumentException(e.getCause().getMessage());
    } catch (TimeoutException e) {
      f.cancel(false);
      throw e;
    }
  }
  @Override
  public String state(Resources language) throws Exception {
    return onMain(
        ()
            -> new JSONObject()
                   .put("mode", mode)
                   .put("message", messageId == 0 ? "" : language.getString(messageId, messageArgs))
                   .put("file",
                       files.movie.isFile() ? prefs.getString("name", language.getString(R.string.movie))
                                            : "")
                   .put("volume", currentVolume().percent())
                   .put("remotePlay", air != null && air.remote.available())
                   .put("remoteStatus",
                       air != null && air.remote.result != 0 ? language.getString(air.remote.result) : "")
                   .put("playing", film != null && film.player.isPlaying())
                   .put("position", film != null ? film.player.getCurrentPosition() : position)
                   .put("duration", film == null ? 0 : Math.max(0, film.player.getDuration()))
                   .put("audio", film == null ? new JSONArray() : film.tracks(language, C.TRACK_TYPE_AUDIO))
                   .put("subs", film == null ? new JSONArray() : film.tracks(language, C.TRACK_TYPE_TEXT))
                   .put("ready", film != null && film.player.getPlayWhenReady())
                   .put("canPause", film != null && film.pauseOnToggle())
                   .put("playerState", film == null ? 0 : film.player.getPlaybackState())
                   .put("airPort", air == null ? 0 : air.listenPort)
                   .put("lateVideoDrops", air == null ? 0 : air.droppedVideo)
                   .put("mediaRecoveries", air == null ? 0 : air.recoveries)
                   .put("videoFrames", air == null ? 0 : air.videoFrames)
                   .put("missed", air == null ? 0 : air.missedInputs)
                   .put("audioPackets", air == null ? 0 : air.audioPackets)
                   .put("underruns", air == null ? 0 : air.underruns)
                   .put("profile", fullscreenProfile ? "full" : "window")
                   .put("scale", scale)
                   .put("zoom", zoom)
                   .put("offset", offset)
                   .put("buffer", buffer)
                   .toString());
  }
  @Override
  public void command(String cmd, String value, Resources language) throws Exception {
    onMain(() -> {
      switch (cmd) {
        case "mode":
          switchMode(value);
          break;
        case "profile":
          if (!value.equals("full") && !value.equals("window"))
            throw new IllegalArgumentException(language.getString(R.string.bad_request));
          setProfile(value.equals("full"));
          break;
        case "volume":
          currentVolume().setPercent(clamp(value, 0, 100));
          break;
        case "mute":
          if (!value.equals("on") && !value.equals("off"))
            throw new IllegalArgumentException(language.getString(R.string.bad_request));
          currentVolume().mute(value.equals("on"));
          break;
        case "remotePlay":
          if (!mode.equals("air") || air == null)
            throw new IllegalStateException(language.getString(R.string.no_air));
          air.remote.toggle(language);
          break;
        case "toggle":
          toggle();
          break;
        case "play":
          playFilm();
          break;
        case "pause":
          if (film != null)
            film.player.pause();
          break;
        case "seek":
          if (film != null)
            film.player.seekTo(clamp(value, 0, Integer.MAX_VALUE));
          break;
        case "audio":
        case "subs":
          if (film != null)
            film.select(language, cmd.equals("audio") ? C.TRACK_TYPE_AUDIO : C.TRACK_TYPE_TEXT, value);
          break;
        default:
          setting(cmd, value);
      }
      return null;
    });
  }
  @Override
  public void beforeReplace() {
    try {
      onMain(() -> {
        releaseFilm();
        replacing = true;
        desiredPlay = true;
        position = 0;
        SharedPreferences.Editor ed = prefs.edit()
                                          .remove("name")
                                          .remove("position")
                                          .remove("track" + C.TRACK_TYPE_AUDIO)
                                          .remove("track" + C.TRACK_TYPE_TEXT);
        for (String k : prefs.getAll().keySet())
          if (k.startsWith("sub-"))
            ed.remove(k);
        ed.apply();
        if (mode.equals("film")) {
          captions.setText("");
          bitmapCue.setImageDrawable(null);
          banner(R.string.waiting_movie);
        }
        return null;
      });
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
  @Override
  public void replacementFailed() throws Exception {
    onMain(() -> {
      if (replacing) {
        replacing = false;
        if (mode.equals("film")) {
          banner(R.string.upload_interrupted);
          if (files.movie.isFile())
            startMedia();
        }
      }
      return null;
    });
  }
  @Override
  public void uploaded(boolean sub, String name) {
    try {
      onMain(() -> {
        replacing = false;
        if (sub) {
          File[] all = files.subtitles();
          if (all.length > 0)
            prefs.edit().putString(all[all.length - 1].getName(), name).apply();
          if (film != null)
            film.load(film.player.getCurrentPosition(), film.player.getPlayWhenReady());
        } else {
          if (!name.isEmpty())
            prefs.edit().putString("name", name).apply();
          if (mode.equals("film")) {
            if (files.movie.isFile())
              startMedia();
            else
              banner(R.string.upload_via_remote);
          }
        }
        return null;
      });
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
