package com.wesbos.homehq;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.format.DateFormat;
import android.media.ExifInterface;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Full-screen photo slideshow from a folder on the device (the kiosk's files/photos). Shuffles the
 * folder, shows each photo for a few seconds with a cross-fade, and rescans the folder on every
 * pass and whenever PhotoServer changes it. Needs no network. With no photos it says where to add them.
 * Each photo fits the screen's height; the space beside it shows a blurred, darkened copy of the same
 * photo instead of black bars. The time and date sit in the bottom-left corner over the photos.
 * In strip mode a Filmstrip shows the photos side by side instead, centring each in turn.
 */
final class Slideshow extends FrameLayout {
  static final long FADE_MS = 1000;
  static final long SWIPE_MS = 350;
  static final int HISTORY = 30; // photos remembered for swiping back
  static final int BACKDROP_SCALE = 16; // the blurred backdrop is 1/16 size, drawn scaled up
  static final int BACKDROP_RADIUS = 3;

  private final File dir;
  private final Handler handler = new Handler(Looper.getMainLooper());
  // Two slots cross-fade; each holds a photo over its blurred backdrop.
  private final FrameLayout[] views = new FrameLayout[2];
  private final ImageView[] photos = new ImageView[2];
  private final ImageView[] backdrops = new ImageView[2];
  private final Bitmap[] bitmaps = new Bitmap[2];
  private final Bitmap[] blurs = new Bitmap[2];
  private final TextView hint;
  private final LinearLayout clock;
  private final TextView clockTime;
  private final TextView clockDate;
  private final Filmstrip strip;
  private final List<File> queue = new ArrayList<>();
  private final List<File> history = new ArrayList<>(); // last is the photo on screen
  private int front;
  private long slideMs = 15000;
  private int edgeFadePx; // 0: hard edges
  private boolean clockShown = true;
  private boolean running, loading, stripMode;
  private String serverHint = "";

  private final Runnable next = () -> advance(0);

  private final BroadcastReceiver clockChange = new BroadcastReceiver() {
    @Override
    public void onReceive(Context context, Intent intent) {
      updateClock();
    }
  };

  Slideshow(Context context, File dir) {
    super(context);
    this.dir = dir;
    setBackgroundColor(Color.BLACK);
    setClickable(true); // keep touches off the page underneath; MainActivity handles them
    for (int i = 0; i < 2; i++) {
      views[i] = new FrameLayout(context);
      views[i].setAlpha(0f);
      backdrops[i] = new ImageView(context);
      backdrops[i].setScaleType(ImageView.ScaleType.CENTER_CROP);
      views[i].addView(backdrops[i], new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
      photos[i] = new ImageView(context);
      photos[i].setScaleType(ImageView.ScaleType.FIT_CENTER);
      views[i].addView(photos[i], new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
      addView(views[i], new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
    }
    strip = new Filmstrip(context, dir);
    strip.setVisibility(View.GONE);
    addView(strip, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
    clockTime = clockText(context, 68, "sans-serif-light");
    clockDate = clockText(context, 22, "sans-serif");
    clock = new LinearLayout(context);
    clock.setOrientation(LinearLayout.VERTICAL);
    clock.addView(clockTime);
    clock.addView(clockDate);
    clock.setVisibility(View.GONE);
    int margin = dp(32);
    LayoutParams clockPosition = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
        Gravity.BOTTOM | Gravity.START);
    clockPosition.setMargins(margin, margin, margin, margin);
    addView(clock, clockPosition);
    hint = new TextView(context);
    hint.setTextColor(Color.rgb(200, 200, 200));
    hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
    hint.setGravity(Gravity.CENTER);
    hint.setVisibility(View.GONE);
    addView(hint, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
  }

  private TextView clockText(Context context, int sp, String family) {
    TextView t = new TextView(context);
    t.setTextColor(Color.WHITE);
    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    t.setTypeface(Typeface.create(family, Typeface.NORMAL));
    t.setShadowLayer(dp(6), 0, dp(1), 0xB0000000);
    t.setIncludeFontPadding(false);
    return t;
  }

  private int dp(int v) {
    return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
  }

  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    IntentFilter f = new IntentFilter(Intent.ACTION_TIME_TICK);
    f.addAction(Intent.ACTION_TIME_CHANGED);
    f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
    f.addAction(Intent.ACTION_LOCALE_CHANGED);
    getContext().registerReceiver(clockChange, f);
    updateClock();
  }

  @Override
  protected void onDetachedFromWindow() {
    getContext().unregisterReceiver(clockChange);
    super.onDetachedFromWindow();
  }

  /** The time in the system's 12/24-hour format, and the date as "Saturday, 31 October". */
  private void updateClock() {
    Date now = new Date();
    clockTime.setText(DateFormat.getTimeFormat(getContext()).format(now));
    clockDate.setText(new SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(now));
  }

  File dir() {
    return dir;
  }

  /** Shows or hides the time and date over the photos. */
  void setClockShown(boolean shown) {
    clockShown = shown;
    if (!shown) clock.setVisibility(View.GONE);
    else if (hint.getVisibility() != View.VISIBLE && running) clock.setVisibility(View.VISIBLE);
  }

  /** Darkens the blurred backdrop by percent (0-90). */
  void setBackdropDim(int percent) {
    int v = Math.round(255 * (100 - Math.max(0, Math.min(90, percent))) / 100f);
    for (ImageView b : backdrops) b.setColorFilter(Color.rgb(v, v, v), PorterDuff.Mode.MULTIPLY);
  }

  /** Fades a photo's left and right edges into the backdrop over px screen pixels; 0 turns it off. */
  void setEdgeFade(int px) {
    edgeFadePx = Math.max(0, px);
  }

  void setSlideMs(long ms) {
    slideMs = Math.max(3000, ms);
    strip.setHoldMs(slideMs);
  }

  /** Strip mode shows the photos side by side, sliding to the next every slide time; otherwise one at a time. */
  void setStrip(boolean on) {
    if (on == stripMode) return;
    boolean wasRunning = running;
    stop();
    strip.setVisibility(View.GONE);
    stripMode = on;
    if (wasRunning) start();
  }

  /** Text for the empty screen: how to reach the upload page, or why it is off. */
  void setServerHint(String text) {
    serverHint = text;
    if (hint.getVisibility() == View.VISIBLE) showHint();
  }

  void start() {
    if (running) return;
    running = true;
    queue.clear();
    showNext();
  }

  void stop() {
    running = false;
    handler.removeCallbacks(next);
    strip.stop();
  }

  /** The folder changed: start a new pass now, so new photos show up and deleted ones go. */
  void reload() {
    queue.clear();
    strip.reload();
    if (!running) return;
    if (stripMode && strip.isRunning() && !listPhotos(dir).isEmpty()) return;
    handler.removeCallbacks(next);
    showNext();
  }

  static List<File> listPhotos(File dir) {
    List<File> out = new ArrayList<>();
    File[] files = dir.listFiles();
    if (files == null) return out;
    for (File f : files) {
      if (f.isFile() && PhotoServer.isPhotoName(f.getName())) out.add(f);
    }
    return out;
  }

  /** A swipe: dir 1 shows the next photo, -1 the one before; it then stays the full slide time. */
  void swipe(int dir) {
    if (!running) return;
    if (stripMode) {
      strip.step(dir);
      return;
    }
    if (loading || hint.getVisibility() == View.VISIBLE) return;
    if (dir > 0) {
      handler.removeCallbacks(next);
      advance(1);
    } else if (history.size() >= 2) {
      handler.removeCallbacks(next);
      history.remove(history.size() - 1);
      show(history.get(history.size() - 1), -1);
    }
  }

  private void showNext() {
    advance(0);
  }

  /** Shows the next photo in the shuffle, fading (direction 0) or sliding in from the right (1). */
  private void advance(int direction) {
    if (!running || loading) return;
    if (stripMode) {
      if (!listPhotos(dir).isEmpty()) {
        if (!strip.isRunning()) {
          clearImages();
          hint.setVisibility(View.GONE);
          clock.setVisibility(clockShown ? View.VISIBLE : View.GONE);
          strip.setVisibility(View.VISIBLE);
          strip.start();
        }
        return;
      }
      strip.stop();
      strip.setVisibility(View.GONE);
    }
    if (queue.isEmpty()) {
      queue.addAll(listPhotos(dir));
      Collections.shuffle(queue);
    }
    if (queue.isEmpty()) {
      showHint();
      handler.postDelayed(next, slideMs);
      return;
    }
    File f = queue.remove(0);
    history.add(f);
    if (history.size() > HISTORY) history.remove(0);
    show(f, direction);
  }

  /** Decodes f off the main thread and brings it in; direction as in advance, -1 slides in from the left. */
  private void show(File f, int direction) {
    hint.setVisibility(View.GONE);
    clock.setVisibility(clockShown ? View.VISIBLE : View.GONE);
    int w = Math.max(getWidth(), 1280), h = Math.max(getHeight(), 800);
    int fade = edgeFadePx;
    loading = true;
    new Thread(() -> {
      Bitmap decoded = decode(f, w, h);
      Bitmap b = decoded != null && fade > 0 ? softenEdges(decoded, w, h, fade) : decoded;
      Bitmap blurred = b == null ? null : Filmstrip.blur(b, BACKDROP_SCALE, BACKDROP_RADIUS);
      handler.post(() -> {
        loading = false;
        if (!running) {
          if (b != null) b.recycle();
          if (blurred != null) blurred.recycle();
          return;
        }
        if (b == null) {
          Log.w(MainActivity.TAG, "Could not decode photo " + f.getName() + ", skipping");
          history.remove(f);
          handler.post(next);
          return;
        }
        crossFade(b, blurred, direction);
        handler.postDelayed(next, slideMs);
      });
    }, "slideshow-decode").start();
  }

  private void crossFade(Bitmap b, Bitmap blurred, int dir) {
    int back = 1 - front;
    final Bitmap old = bitmaps[front];
    final Bitmap oldBlur = blurs[front];
    final int oldIndex = front;
    bitmaps[back] = b;
    blurs[back] = blurred;
    photos[back].setImageBitmap(b);
    backdrops[back].setImageBitmap(blurred);
    views[back].bringToFront();
    clock.bringToFront();
    hint.bringToFront();
    views[back].animate().cancel();
    views[oldIndex].animate().cancel();
    views[oldIndex].setTranslationX(0);
    Runnable done = () -> {
      // A newer fade or swipe has put its photo in that slot: keep it.
      if (front == oldIndex) return;
      views[oldIndex].setAlpha(0f);
      views[oldIndex].setTranslationX(0);
      photos[oldIndex].setImageDrawable(null);
      backdrops[oldIndex].setImageDrawable(null);
      if (old != null && bitmaps[oldIndex] == old) {
        bitmaps[oldIndex] = null;
        old.recycle();
      }
      if (oldBlur != null && blurs[oldIndex] == oldBlur) {
        blurs[oldIndex] = null;
        oldBlur.recycle();
      }
    };
    if (dir == 0) {
      views[back].setTranslationX(0);
      views[back].animate().alpha(1f).setDuration(FADE_MS).withEndAction(done).start();
    } else {
      // A swipe: the new photo slides in from that side and pushes the old one out.
      int w = getWidth();
      views[oldIndex].setAlpha(1f);
      views[back].setAlpha(1f);
      views[back].setTranslationX(dir * w);
      views[oldIndex].animate().translationX(-dir * w).setDuration(SWIPE_MS).start();
      views[back].animate().translationX(0).setDuration(SWIPE_MS).withEndAction(done).start();
    }
    front = back;
  }

  private void showHint() {
    clearImages();
    clock.setVisibility(View.GONE);
    hint.setText("No photos yet\n\n" + serverHint);
    hint.setVisibility(View.VISIBLE);
  }

  private void clearImages() {
    for (int i = 0; i < 2; i++) {
      views[i].animate().cancel();
      views[i].setAlpha(0f);
      views[i].setTranslationX(0);
      photos[i].setImageDrawable(null);
      backdrops[i].setImageDrawable(null);
      if (bitmaps[i] != null) {
        bitmaps[i].recycle();
        bitmaps[i] = null;
      }
      if (blurs[i] != null) {
        blurs[i].recycle();
        blurs[i] = null;
      }
    }
  }

  /**
   * The photo with its left and right edges fading to transparent over fadePx as shown on a w×h
   * screen, so it blends into the backdrop. Unchanged if it fills the screen's width.
   */
  static Bitmap softenEdges(Bitmap b, int w, int h, int fadePx) {
    float scale = Math.min((float) w / b.getWidth(), (float) h / b.getHeight());
    if (b.getWidth() * scale >= w - 1) return b;
    float band = Math.min(b.getWidth() / 3f, fadePx / scale);
    Bitmap m;
    try {
      m = b.isMutable() ? b : b.copy(Bitmap.Config.ARGB_8888, true);
    } catch (OutOfMemoryError e) {
      return b;
    }
    if (m == null) return b;
    if (m != b) b.recycle();
    m.setHasAlpha(true);
    Canvas c = new Canvas(m);
    Paint p = new Paint();
    p.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
    int bw = m.getWidth();
    p.setShader(new LinearGradient(0, 0, band, 0, 0x00000000, 0xFF000000, Shader.TileMode.CLAMP));
    c.drawRect(0, 0, band, m.getHeight(), p);
    p.setShader(new LinearGradient(bw - band, 0, bw, 0, 0xFF000000, 0x00000000, Shader.TileMode.CLAMP));
    c.drawRect(bw - band, 0, bw, m.getHeight(), p);
    return m;
  }

  /** Decodes at no more than about twice the screen size, turned upright from its EXIF tag. */
  static Bitmap decode(File f, int w, int h) {
    BitmapFactory.Options o = new BitmapFactory.Options();
    o.inJustDecodeBounds = true;
    BitmapFactory.decodeFile(f.getPath(), o);
    if (o.outWidth <= 0 || o.outHeight <= 0) return null;
    int sample = 1;
    while (o.outWidth / (sample * 2) >= w && o.outHeight / (sample * 2) >= h) sample *= 2;
    o = new BitmapFactory.Options();
    o.inSampleSize = sample;
    Bitmap b;
    try {
      b = BitmapFactory.decodeFile(f.getPath(), o);
    } catch (OutOfMemoryError e) {
      return null;
    }
    if (b == null) return null;
    int degrees = 0;
    try {
      int tag = new ExifInterface(f.getPath()).getAttributeInt(
          ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
      if (tag == ExifInterface.ORIENTATION_ROTATE_90) degrees = 90;
      else if (tag == ExifInterface.ORIENTATION_ROTATE_180) degrees = 180;
      else if (tag == ExifInterface.ORIENTATION_ROTATE_270) degrees = 270;
    } catch (IOException e) {
      // No EXIF (PNG, WebP): show as is.
    }
    if (degrees == 0) return b;
    Matrix m = new Matrix();
    m.postRotate(degrees);
    try {
      Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
      if (r != b) b.recycle();
      return r;
    } catch (OutOfMemoryError e) {
      return b;
    }
  }

  /** The frame's Wi-Fi IPv4 address (wlan* first, else any other), or null when it has none. */
  static String wifiAddress() {
    try {
      String other = null;
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!ni.isUp() || ni.isLoopback()) continue;
        for (InetAddress a : Collections.list(ni.getInetAddresses())) {
          if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
          if (ni.getName().startsWith("wlan")) return a.getHostAddress();
          if (other == null) other = a.getHostAddress();
        }
      }
      return other;
    } catch (Exception e) {
      Log.w(MainActivity.TAG, "Could not read network addresses", e);
    }
    return null;
  }
}
