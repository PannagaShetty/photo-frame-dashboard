package com.wesbos.homehq;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;
import android.view.View;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The photos side by side, each scaled to the screen's height, so portrait photos on a landscape
 * screen leave no black bars. One photo sits in the centre with its neighbours on both sides; it
 * stays still for the hold time, then the strip slides until the next photo is centred. Only a
 * few photos around the centre are kept in memory; each is decoded off the main thread as the
 * strip needs it. The folder is shuffled on every pass, like Slideshow. The photos beside the
 * centre are softly blurred and dimmed, more the further they are from it, so the eye goes to the
 * centred one; the blur is a small copy made at decode time, drawn scaled up.
 */
final class Filmstrip extends View {
  static final int MAX_TILES = 8;
  static final int GAP_PX = 4;
  static final long SLIDE_MS = 1000;
  static final long SWIPE_MS = 400;
  static final int BLUR_SCALE = 4; // the blurred copy is 1/4 size
  static final int BLUR_RADIUS = 2; // in pixels of the small copy: a light blur, faces stay recognisable
  static final int DIM_ALPHA = 64; // about 25% black over the side photos

  private static final class Tile {
    final Bitmap bitmap;
    final Bitmap blurred; // small, or null if it couldn't be made
    final float x; // position along the strip

    Tile(Bitmap bitmap, Bitmap blurred, float x) {
      this.bitmap = bitmap;
      this.blurred = blurred;
      this.x = x;
    }
  }

  private final File dir;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final List<Tile> tiles = new ArrayList<>();
  private final List<File> queue = new ArrayList<>();
  private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final Paint blurPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final Paint dimPaint = new Paint();
  private final RectF dst = new RectF();
  private long holdMs = 5000;
  private boolean running, loading, sliding, holdDone;
  private File lastFile;
  private int current = -1; // index of the centred tile, -1 until enough photos are loaded
  private float scroll; // strip position at the screen's left edge
  private float slideFrom, slideTo;
  private int slideDir = 1; // +1 to the next photo, -1 back to the previous one
  private long slideMs = SLIDE_MS;
  private long slideStartNs;
  // Bumped by stop(), so a decode that finishes afterwards is dropped.
  private int generation;

  private final Runnable holdEnd = () -> {
    holdDone = true;
    maybeSlide();
  };

  private final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
    @Override
    public void doFrame(long ns) {
      if (!running || !sliding) return;
      if (slideStartNs == 0) slideStartNs = ns;
      float t = Math.min(1f, (ns - slideStartNs) / 1e6f / slideMs);
      float eased = (float) (1 - Math.cos(Math.PI * t)) / 2;
      scroll = slideFrom + (slideTo - slideFrom) * eased;
      invalidate();
      if (t < 1) {
        Choreographer.getInstance().postFrameCallback(this);
        return;
      }
      sliding = false;
      current += slideDir;
      trim();
      hold();
      fill();
    }
  };

  Filmstrip(Context context, File dir) {
    super(context);
    this.dir = dir;
  }

  void setHoldMs(long ms) {
    holdMs = ms;
  }

  boolean isRunning() {
    return running;
  }

  void start() {
    if (running) return;
    running = true;
    current = -1;
    scroll = 0;
    fill();
  }

  void stop() {
    running = false;
    generation++;
    loading = false;
    sliding = false;
    handler.removeCallbacks(holdEnd);
    Choreographer.getInstance().removeFrameCallback(frame);
    // Dropped, not recycled: the last frame drawn may still use them.
    tiles.clear();
    queue.clear();
    current = -1;
    invalidate();
  }

  /** The folder changed: the next photo comes from a fresh pass. Photos on screen stay. */
  void reload() {
    queue.clear();
  }

  @Override
  protected void onSizeChanged(int w, int h, int oldw, int oldh) {
    super.onSizeChanged(w, h, oldw, oldh);
    if (running && (h != oldh || w != oldw)) {
      stop();
      start();
    }
  }

  @Override
  protected void onDraw(Canvas canvas) {
    if (current < 0) return;
    int w = getWidth();
    for (Tile t : tiles) {
      float x = t.x - scroll;
      int tw = t.bitmap.getWidth();
      if (x >= w || x + tw <= 0) continue;
      canvas.drawBitmap(t.bitmap, x, 0, paint);
      // 0 when centred, 1 once a whole photo width away.
      float side = Math.min(1f, Math.abs(x + tw / 2f - w / 2f) / tw);
      if (side <= 0.01f) continue;
      dst.set(x, 0, x + tw, t.bitmap.getHeight());
      if (t.blurred != null) {
        blurPaint.setAlpha(Math.round(255 * side));
        canvas.drawBitmap(t.blurred, null, dst, blurPaint);
      }
      dimPaint.setColor(Color.argb(Math.round(DIM_ALPHA * side), 0, 0, 0));
      canvas.drawRect(dst, dimPaint);
    }
  }

  /** The scroll that puts tile i in the middle of the screen. */
  private float centred(int i) {
    Tile t = tiles.get(i);
    return t.x + t.bitmap.getWidth() / 2f - getWidth() / 2f;
  }

  private void hold() {
    holdDone = false;
    handler.removeCallbacks(holdEnd);
    handler.postDelayed(holdEnd, holdMs);
  }

  /** A swipe: slides one photo forward (dir 1) or back (-1) now, if that photo is loaded. */
  void step(int dir) {
    if (!running || sliding || current < 0) return;
    if (current + dir < 0 || current + dir >= tiles.size()) return;
    handler.removeCallbacks(holdEnd);
    startSlide(dir, SWIPE_MS);
  }

  /** After the hold, slides to the next photo; if it isn't decoded yet, fill() calls back. */
  private void maybeSlide() {
    if (!running || sliding || !holdDone || current < 0 || current + 1 >= tiles.size()) return;
    startSlide(1, SLIDE_MS);
  }

  private void startSlide(int dir, long ms) {
    slideDir = dir;
    slideMs = ms;
    slideFrom = scroll;
    slideTo = centred(current + dir);
    sliding = true;
    slideStartNs = 0;
    Choreographer.getInstance().postFrameCallback(frame);
  }

  /** Drops photos that have scrolled fully off the left edge. */
  private void trim() {
    while (current > 0 && tiles.get(0).x + tiles.get(0).bitmap.getWidth() < scroll) {
      tiles.remove(0);
      current--;
    }
  }

  private float rightEdge() {
    if (tiles.isEmpty()) return 0;
    Tile last = tiles.get(tiles.size() - 1);
    return last.x + last.bitmap.getWidth();
  }

  /** Decodes photos until the strip reaches well past the right edge of the next slide. */
  private void fill() {
    int h = getHeight();
    int w = getWidth();
    if (loading || h == 0 || tiles.size() >= MAX_TILES) return;
    if (current >= 0 && tiles.size() > current + 1 && rightEdge() >= scroll + 2.5f * w) return;
    if (queue.isEmpty()) {
      queue.addAll(Slideshow.listPhotos(dir));
      Collections.shuffle(queue);
      // A new pass doesn't start with the photo that ended the last one.
      if (queue.size() > 1 && queue.get(0).equals(lastFile)) Collections.swap(queue, 0, queue.size() - 1);
    }
    if (queue.isEmpty()) return;
    File f = queue.remove(0);
    lastFile = f;
    int gen = generation;
    loading = true;
    new Thread(() -> {
      Bitmap b = load(f, h);
      Bitmap blurred = b == null ? null : blur(b, BLUR_SCALE, BLUR_RADIUS);
      handler.post(() -> {
        if (gen != generation || !running) return;
        loading = false;
        if (b == null) {
          Log.w(MainActivity.TAG, "Could not decode photo " + f.getName() + ", skipping");
        } else {
          tiles.add(new Tile(b, blurred, tiles.isEmpty() ? 0 : rightEdge() + GAP_PX));
          if (current < 0) pickFirst();
        }
        maybeSlide();
        fill();
      });
    }, "filmstrip-decode").start();
  }

  /** Starts on the first photo with enough photos on both sides to fill the screen beside it. */
  private void pickFirst() {
    int w = getWidth();
    for (int i = 1; i < tiles.size(); i++) {
      Tile t = tiles.get(i);
      float side = (w - t.bitmap.getWidth()) / 2f;
      boolean filled = t.x - GAP_PX >= side && rightEdge() - (t.x + t.bitmap.getWidth()) - GAP_PX >= side;
      if (filled || tiles.size() >= MAX_TILES / 2) {
        current = i;
        scroll = centred(i);
        invalidate();
        hold();
        return;
      }
    }
  }

  /** A small blurred copy: shrunk by scale, then two box-blur passes each way of the given radius. */
  static Bitmap blur(Bitmap b, int scale, int radius) {
    int w = Math.max(1, b.getWidth() / scale);
    int h = Math.max(1, b.getHeight() / scale);
    try {
      Bitmap small = Bitmap.createScaledBitmap(b, w, h, true);
      if (small == b) small = b.copy(Bitmap.Config.ARGB_8888, true);
      int[] px = new int[w * h];
      int[] tmp = new int[w * h];
      small.getPixels(px, 0, w, 0, 0, w, h);
      for (int pass = 0; pass < 2; pass++) {
        boxBlur(px, tmp, w, h, 1, w, radius); // rows
        boxBlur(tmp, px, h, w, w, 1, radius); // columns
      }
      Bitmap out = small.isMutable() ? small : small.copy(Bitmap.Config.ARGB_8888, true);
      if (out != small) small.recycle();
      out.setPixels(px, 0, w, 0, 0, w, h);
      return out;
    } catch (OutOfMemoryError e) {
      return null;
    }
  }

  /**
   * Averages each pixel with r neighbours along one direction: lines of length len, count lines,
   * step between neighbours, stride between lines' first pixels.
   */
  private static void boxBlur(int[] in, int[] out, int len, int count, int step, int stride, int r) {
    for (int line = 0; line < count; line++) {
      int base = line * stride;
      int sa = 0, sr = 0, sg = 0, sb = 0;
      for (int i = -r; i <= r; i++) {
        int c = in[base + Math.min(len - 1, Math.max(0, i)) * step];
        sa += c >>> 24; sr += (c >> 16) & 0xff; sg += (c >> 8) & 0xff; sb += c & 0xff;
      }
      int n = 2 * r + 1;
      for (int i = 0; i < len; i++) {
        out[base + i * step] = ((sa / n) << 24) | ((sr / n) << 16) | ((sg / n) << 8) | (sb / n);
        int add = in[base + Math.min(len - 1, i + r + 1) * step];
        int sub = in[base + Math.max(0, i - r) * step];
        sa += (add >>> 24) - (sub >>> 24);
        sr += ((add >> 16) & 0xff) - ((sub >> 16) & 0xff);
        sg += ((add >> 8) & 0xff) - ((sub >> 8) & 0xff);
        sb += (add & 0xff) - (sub & 0xff);
      }
    }
  }

  /** The photo upright, scaled to exactly the given height. */
  private static Bitmap load(File f, int h) {
    Bitmap b = Slideshow.decode(f, h, h);
    if (b == null || b.getHeight() == h) return b;
    int w = Math.max(1, Math.round(b.getWidth() * (float) h / b.getHeight()));
    try {
      Bitmap s = Bitmap.createScaledBitmap(b, w, h, true);
      if (s != b) b.recycle();
      return s;
    } catch (OutOfMemoryError e) {
      return b.getHeight() > h ? null : b;
    }
  }
}
