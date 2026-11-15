package com.wesbos.homehq;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The on-frame photo settings: a dark overlay over the running slideshow with one row of large
 * buttons per setting, the current value highlighted. A choice is saved to the kiosk prefs and
 * applied at once through onChange (given the pref key). Closes on Done, or after a minute
 * without a touch. A QR code on the right opens the photo upload page (at the frame's current Wi-Fi
 * address, read each time the panel opens) on a phone. The PIN is never shown here.
 */
final class PhotoSettings extends FrameLayout {
  static final long AUTO_CLOSE_MS = 60000;
  static final int ACCENT = Color.rgb(76, 155, 255);
  static final int SOFT_EDGE_PX = 30;
  static final int SOFT_EDGE_DIM = 15;
  static final int HARD_EDGE_DIM = 40;
  static final int NIGHT_STEP_MIN = 15;
  static final int QR_PANEL_DP = 240;

  interface OnChange {
    void changed(String key);
  }

  /** The photo page URL right now, or null with the reason shown instead of the QR code. */
  interface UploadPage {
    String url();

    String unavailableReason();
  }

  /** One setting: its button labels, which one is current, and what choosing one does. */
  private abstract static class Row {
    final String label;
    final String[] names;
    final List<TextView> buttons = new ArrayList<>();

    Row(String label, String... names) {
      this.label = label;
      this.names = names;
    }

    abstract int current();

    abstract String choose(int i); // returns the pref key it changed
  }

  private final SharedPreferences prefs;
  private final OnChange onChange;
  private final Runnable onClose;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final List<Row> rows = new ArrayList<>();
  private final List<Runnable> refreshers = new ArrayList<>(); // the night time rows
  private final Runnable autoClose = this::close;
  private final UploadPage uploadPage;
  private ImageView qrImage;
  private TextView qrCaption;
  private String qrShown; // the URL the QR image currently holds

  PhotoSettings(Context context, SharedPreferences prefs, OnChange onChange, Runnable onClose,
      UploadPage uploadPage) {
    super(context);
    this.prefs = prefs;
    this.onChange = onChange;
    this.onClose = onClose;
    this.uploadPage = uploadPage;
    setBackgroundColor(0xD9000000);
    setClickable(true); // keep touches off the photos and page underneath
    setVisibility(View.GONE);

    // On: photo edges fade into a lightly darkened backdrop. Off: hard edges, darker backdrop.
    rows.add(new Row("Soft edges", "On", "Off") {
      @Override
      int current() {
        return prefs.getInt(MainActivity.PREF_EDGE_FADE, 0) > 0 ? 0 : 1;
      }

      @Override
      String choose(int i) {
        prefs.edit()
            .putInt(MainActivity.PREF_EDGE_FADE, i == 0 ? SOFT_EDGE_PX : 0)
            .putInt(MainActivity.PREF_BG_DIM, i == 0 ? SOFT_EDGE_DIM : HARD_EDGE_DIM)
            .apply();
        return MainActivity.PREF_EDGE_FADE;
      }
    });
    rows.add(intRow("Seconds per photo", MainActivity.PREF_SLIDE, MainActivity.DEFAULT_SLIDE_S,
        new int[] {5, 8, 12, 20, 30}, "5", "8", "12", "20", "30"));
    rows.add(intRow("Back to photos after", MainActivity.PREF_IDLE, MainActivity.DEFAULT_IDLE_S,
        new int[] {15, 30, 60, 120}, "15 s", "30 s", "1 min", "2 min"));
    rows.add(new Row("Clock and date", "On", "Off") {
      @Override
      int current() {
        return prefs.getBoolean(MainActivity.PREF_CLOCK, true) ? 0 : 1;
      }

      @Override
      String choose(int i) {
        prefs.edit().putBoolean(MainActivity.PREF_CLOCK, i == 0).apply();
        return MainActivity.PREF_CLOCK;
      }
    });
    rows.add(new Row("Swipe to change photos", "On", "Off") {
      @Override
      int current() {
        return prefs.getBoolean(MainActivity.PREF_SWIPE, true) ? 0 : 1;
      }

      @Override
      String choose(int i) {
        prefs.edit().putBoolean(MainActivity.PREF_SWIPE, i == 0).apply();
        return MainActivity.PREF_SWIPE;
      }
    });
    rows.add(new Row("Layout", "One photo", "Carousel") {
      @Override
      int current() {
        return "strip".equals(prefs.getString(MainActivity.PREF_LAYOUT, "single")) ? 1 : 0;
      }

      @Override
      String choose(int i) {
        prefs.edit().putString(MainActivity.PREF_LAYOUT, i == 1 ? "strip" : "single").apply();
        return MainActivity.PREF_LAYOUT;
      }
    });
    rows.add(new Row("Night mode", "On", "Off") {
      @Override
      int current() {
        return prefs.getBoolean(MainActivity.PREF_NIGHT, true) ? 0 : 1;
      }

      @Override
      String choose(int i) {
        prefs.edit().putBoolean(MainActivity.PREF_NIGHT, i == 0).apply();
        return MainActivity.PREF_NIGHT;
      }
    });

    LinearLayout column = new LinearLayout(context);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setPadding(dp(40), dp(28), dp(40), dp(28));
    TextView title = text(context, "Photo settings", 30, Color.WHITE);
    column.addView(title);
    for (Row row : rows) column.addView(rowView(context, row));
    column.addView(timeView(context, "Dark from", MainActivity.PREF_NIGHT_START, MainActivity.DEFAULT_NIGHT_START));
    column.addView(timeView(context, "Photos back at", MainActivity.PREF_NIGHT_END, MainActivity.DEFAULT_NIGHT_END));
    TextView done = button(context, "Done");
    done.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
    done.setOnClickListener(v -> close());
    styleButton(done, true);
    LinearLayout.LayoutParams doneSize = new LinearLayout.LayoutParams(dp(200), dp(64));
    doneSize.gravity = Gravity.END;
    doneSize.topMargin = dp(24);
    column.addView(done, doneSize);

    LinearLayout sides = new LinearLayout(context);
    sides.setOrientation(LinearLayout.HORIZONTAL);
    sides.addView(column, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
    sides.addView(qrView(context), new LinearLayout.LayoutParams(dp(QR_PANEL_DP + 40),
        LinearLayout.LayoutParams.WRAP_CONTENT));

    ScrollView scroll = new ScrollView(context);
    scroll.addView(sides);
    addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
  }

  boolean isOpen() {
    return getVisibility() == View.VISIBLE;
  }

  void open() {
    refresh();
    setVisibility(View.VISIBLE);
    bringToFront();
    handler.removeCallbacks(autoClose);
    handler.postDelayed(autoClose, AUTO_CLOSE_MS);
  }

  void close() {
    handler.removeCallbacks(autoClose);
    if (!isOpen()) return;
    setVisibility(View.GONE);
    onClose.run();
  }

  @Override
  public boolean dispatchTouchEvent(MotionEvent e) {
    handler.removeCallbacks(autoClose);
    handler.postDelayed(autoClose, AUTO_CLOSE_MS);
    return super.dispatchTouchEvent(e);
  }

  private Row intRow(String label, String key, int fallback, int[] values, String... names) {
    return new Row(label, names) {
      @Override
      int current() {
        int v = prefs.getInt(key, fallback);
        for (int i = 0; i < values.length; i++) if (values[i] == v) return i;
        return -1; // a value set over adb that isn't one of the buttons
      }

      @Override
      String choose(int i) {
        prefs.edit().putInt(key, values[i]).apply();
        return key;
      }
    };
  }

  private View rowView(Context context, Row row) {
    LinearLayout line = new LinearLayout(context);
    line.setOrientation(LinearLayout.HORIZONTAL);
    line.setGravity(Gravity.CENTER_VERTICAL);
    line.setPadding(0, dp(14), 0, 0);
    TextView label = text(context, row.label, 20, Color.rgb(220, 220, 220));
    line.addView(label, new LinearLayout.LayoutParams(dp(300), LinearLayout.LayoutParams.WRAP_CONTENT));
    for (int i = 0; i < row.names.length; i++) {
      TextView b = button(context, row.names[i]);
      final int choice = i;
      b.setOnClickListener(v -> {
        String key = row.choose(choice);
        refresh();
        onChange.changed(key);
      });
      row.buttons.add(b);
      LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(56), 1f);
      size.setMargins(dp(4), 0, dp(4), 0);
      line.addView(b, size);
    }
    // Rows with fewer buttons keep the same button width as the longest row.
    int spare = 5 - row.names.length;
    if (spare > 0) line.addView(new View(context), new LinearLayout.LayoutParams(0, 1, spare));
    return line;
  }

  /** A time of day with - and + buttons, in NIGHT_STEP_MIN steps, wrapping past midnight. */
  private View timeView(Context context, String labelText, String key, int fallback) {
    LinearLayout line = new LinearLayout(context);
    line.setOrientation(LinearLayout.HORIZONTAL);
    line.setGravity(Gravity.CENTER_VERTICAL);
    line.setPadding(0, dp(14), 0, 0);
    TextView label = text(context, labelText, 20, Color.rgb(220, 220, 220));
    line.addView(label, new LinearLayout.LayoutParams(dp(300), LinearLayout.LayoutParams.WRAP_CONTENT));
    TextView minus = button(context, "\u2212");
    TextView value = text(context, "", 24, Color.WHITE);
    value.setGravity(Gravity.CENTER);
    TextView plus = button(context, "+");
    styleButton(minus, false);
    styleButton(plus, false);
    Runnable show = () -> {
      int m = prefs.getInt(key, fallback);
      value.setText(String.format(Locale.ROOT, "%02d:%02d", m / 60, m % 60));
    };
    refreshers.add(show);
    for (int step : new int[] {-NIGHT_STEP_MIN, NIGHT_STEP_MIN}) {
      (step < 0 ? minus : plus).setOnClickListener(v -> {
        int m = prefs.getInt(key, fallback);
        // Snap a value set over adb to the step, then move one step.
        m = step < 0 ? (m + NIGHT_STEP_MIN - 1) / NIGHT_STEP_MIN * NIGHT_STEP_MIN - NIGHT_STEP_MIN
            : m / NIGHT_STEP_MIN * NIGHT_STEP_MIN + NIGHT_STEP_MIN;
        prefs.edit().putInt(key, MainActivity.minuteOfDay(m)).apply();
        show.run();
        onChange.changed(key);
      });
    }
    LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(56), 1f);
    size.setMargins(dp(4), 0, dp(4), 0);
    line.addView(minus, size);
    line.addView(value, new LinearLayout.LayoutParams(0, dp(56), 1f));
    line.addView(plus, new LinearLayout.LayoutParams(size));
    line.addView(new View(context), new LinearLayout.LayoutParams(0, 1, 2));
    return line;
  }

  /** "Add photos from your phone": a white card with the QR code and the URL under it. */
  private View qrView(Context context) {
    LinearLayout box = new LinearLayout(context);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setGravity(Gravity.CENTER_HORIZONTAL);
    box.setPadding(0, dp(28), dp(40), dp(28));
    TextView heading = text(context, "Add photos from your phone", 20, Color.rgb(220, 220, 220));
    heading.setGravity(Gravity.CENTER);
    box.addView(heading, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    qrImage = new ImageView(context);
    qrImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
    GradientDrawable card = new GradientDrawable();
    card.setCornerRadius(dp(12));
    card.setColor(Color.WHITE);
    qrImage.setBackground(card);
    LinearLayout.LayoutParams qrSize = new LinearLayout.LayoutParams(dp(QR_PANEL_DP), dp(QR_PANEL_DP));
    qrSize.topMargin = dp(14);
    box.addView(qrImage, qrSize);
    qrCaption = text(context, "", 16, Color.rgb(200, 200, 200));
    qrCaption.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams captionSize = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    captionSize.topMargin = dp(10);
    box.addView(qrCaption, captionSize);
    return box;
  }

  private void refreshQr() {
    String url = uploadPage.url();
    if (url == null) {
      qrShown = null;
      qrImage.setVisibility(View.GONE);
      qrCaption.setText(uploadPage.unavailableReason());
      return;
    }
    qrCaption.setText("Scan with the camera, or open\n" + url + "\non the home Wi-Fi.");
    if (url.equals(qrShown)) {
      qrImage.setVisibility(View.VISIBLE);
      return;
    }
    QrCode qr = QrCode.encode(url);
    if (qr == null) {
      qrShown = null;
      qrImage.setVisibility(View.GONE);
      return;
    }
    // Whole pixels per module plus a 4-module quiet zone, so the code stays sharp when scaled.
    int quiet = 4;
    int modules = qr.size + 2 * quiet;
    int scale = Math.max(1, dp(QR_PANEL_DP) / modules);
    int px = modules * scale;
    int[] pixels = new int[px * px];
    for (int y = 0; y < px; y++) {
      for (int x = 0; x < px; x++) {
        int mx = x / scale - quiet, my = y / scale - quiet;
        boolean dark = mx >= 0 && my >= 0 && mx < qr.size && my < qr.size && qr.dark(mx, my);
        pixels[y * px + x] = dark ? Color.BLACK : Color.WHITE;
      }
    }
    qrImage.setImageBitmap(Bitmap.createBitmap(pixels, px, px, Bitmap.Config.ARGB_8888));
    qrImage.setVisibility(View.VISIBLE);
    qrShown = url;
  }

  private void refresh() {
    refreshQr();
    for (Runnable r : refreshers) r.run();
    for (Row row : rows) {
      int current = row.current();
      for (int i = 0; i < row.buttons.size(); i++) styleButton(row.buttons.get(i), i == current);
    }
  }

  private TextView button(Context context, String label) {
    TextView b = text(context, label, 19, Color.WHITE);
    b.setGravity(Gravity.CENTER);
    b.setClickable(true);
    return b;
  }

  private void styleButton(TextView b, boolean selected) {
    GradientDrawable bg = new GradientDrawable();
    bg.setCornerRadius(dp(12));
    bg.setColor(selected ? ACCENT : Color.argb(60, 255, 255, 255));
    if (!selected) bg.setStroke(dp(1), Color.argb(90, 255, 255, 255));
    b.setBackground(bg);
    b.setTextColor(selected ? Color.WHITE : Color.rgb(230, 230, 230));
  }

  private TextView text(Context context, String s, int sp, int color) {
    TextView t = new TextView(context);
    t.setText(s);
    t.setTextColor(color);
    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    return t;
  }

  private int dp(int v) {
    return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
  }
}
