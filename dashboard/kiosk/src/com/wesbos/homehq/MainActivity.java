package com.wesbos.homehq;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Calendar;
import java.util.Locale;

/**
 * Full-screen Home HQ wall tablet: native Home Assistant control cards (HaCards), with the
 * original photo slideshow / night mode / settings panel layered on top exactly as before.
 * - Immersive mode hides the status + navigation bars (true 1280x800).
 * - Controls: hold two fingers still on the screen for 1.5s for launcher/settings/Wi-Fi/refresh.
 *   Optional single-tap Menu button: launch with --ez menu_button true (false removes it).
 * - Set the Home Assistant base URL + a long-lived access token, used on every later launch:
 *     adb shell am start -n com.wesbos.homehq/.MainActivity --es ha_url http://192.168.0.240 --es ha_token <token>
 * - Offer the kiosk as a Home app (--ez home false undoes it), then pick it:
 *     adb shell am start -n com.wesbos.homehq/.MainActivity --ez home true
 *     adb shell cmd package set-home-activity com.wesbos.homehq/.Home
 * - Photo frame: after idle_seconds (default 30) without a touch, a slideshow of the photos stored
 *   on the device covers the cards; a touch dismisses it and is not passed through. It needs
 *   no network, so it keeps working when Home Assistant is unreachable. Photos are added from a
 *   browser on the local network through PhotoServer, once a PIN is set:
 *     adb shell am start -n com.wesbos.homehq/.MainActivity --es photo_pin <pin>
 *   Optional: --ei idle_seconds <n> (0 turns the slideshow off), --ei slide_seconds <n> (default 15)
 *   and --es photo_layout strip (photos side by side, the centred one changing every slide_seconds;
 *   "single", one photo at a time, is the default) and --ei edge_fade_px <n> (single mode: fade the
 *   sides of photos narrower than the screen into the blurred backdrop; 0, the default, is off) and
 *   --ei bg_dim_percent <n> (how much darker the blurred backdrop is; default 15) and
 *   --ez show_clock false (hides the time and date).
 * - Swipe left or right on the photos for the next or previous one (--ez swipe_photos false, or
 *   the settings panel, turns it off; then any touch shows the cards).
 * - Photo settings: hold one finger still on the photos (or Menu > Photo settings) for an on-frame
 *   panel that changes the settings above.
 * - Night mode: from night_start to night_end (minutes after midnight, default 22:00 to 08:30) the
 *   photos are replaced by a black screen at the lowest backlight level. The screen stays on, so
 *   Wi-Fi and touch keep working (this frame drops Wi-Fi while the screen sleeps). A tap shows the
 *   cards at normal brightness; after idle_seconds without a touch it goes dark again. In the
 *   morning the photos come back. --ez night_mode false turns it off.
 */
public class MainActivity extends Activity {
  static final String TAG = "HomeHQ";
  static final String PREFS = "kiosk";
  static final String PREF_MENU_BUTTON = "menu_button";
  static final String PREF_PIN = "photo_pin";
  static final String PREF_IDLE = "idle_seconds";
  static final String PREF_SLIDE = "slide_seconds";
  static final String PREF_LAYOUT = "photo_layout";
  static final String PREF_EDGE_FADE = "edge_fade_px";
  static final String PREF_BG_DIM = "bg_dim_percent";
  static final int DEFAULT_BG_DIM = 15;
  static final String PREF_CLOCK = "show_clock";
  static final String PREF_SWIPE = "swipe_photos";
  static final String PREF_NIGHT = "night_mode";
  static final String PREF_NIGHT_START = "night_start";
  static final String PREF_NIGHT_END = "night_end";
  static final int DEFAULT_NIGHT_START = 22 * 60;
  static final int DEFAULT_NIGHT_END = 8 * 60 + 30;
  static final long NIGHT_CHECK_MS = 20000;
  static final float SWIPE_MIN_PX = 80;
  static final long SETTINGS_HOLD_MS = 1200;
  static final float SETTINGS_SLOP_PX = 40;
  static final int DEFAULT_IDLE_S = 30;
  static final int DEFAULT_SLIDE_S = 15;
  static final int MIN_PIN_LENGTH = 4;
  static final long EXIT_HOLD_MS = 1500;
  static final int CANCEL_POINTER_IDS = 10; // touch ids 0-9
  static final long NAV_CHECK_MS = 5000;
  static final long NAV_REBIND_MS = 1000;
  static final float EXIT_SLOP_PX = 60;

  private HaCards haCards;
  private android.widget.Button menuButton;
  private Slideshow photos;
  private PhotoSettings photoSettings;
  // Night mode: the black screen, and a touch that woke it (the rest of that gesture is dropped).
  private View night;
  private boolean nightGesture;
  // A touch on the photos: a tap opens the cards when it lifts, a still hold opens the settings.
  private boolean settingsHoldPending, settingsHoldFired;
  private float holdX, holdY;
  private PhotoServer photoServer;
  // A touch that dismissed the slideshow: the rest of that gesture is not passed to the cards.
  private boolean swallowGesture;
  private final Handler handler = new Handler(Looper.getMainLooper());
  // Not cleared in onDestroy, so a navigation rebind that has started always finishes.
  private final Handler rebindHandler = new Handler(Looper.getMainLooper());
  private final int[] exitIds = new int[2];
  private final float[] exitX = new float[2];
  private final float[] exitY = new float[2];
  private boolean exitArmed;
  private int lastReloadDay = -1;

  // Wi-Fi reconnecting: refresh the HA cards right away instead of waiting for the next poll.
  private final BroadcastReceiver networkChange = new BroadcastReceiver() {
    @Override
    public void onReceive(Context context, Intent intent) {
      updatePhotoHint(); // the frame's address may have changed
      if (wifiConnected() && haCards != null) {
        Log.i(TAG, "Wi-Fi connected or clock changed, refreshing HA cards");
        haCards.refresh();
      }
    }
  };

  private final Runnable idle = () -> {
    if (isNight()) showNight();
    else showPhotos(true);
  };

  // Starts and ends the night: darkens the photos when the night starts, brings them back in the
  // morning. The cards or the settings panel in use goes dark through the idle timer instead.
  private final Runnable nightCheck = new Runnable() {
    @Override
    public void run() {
      handler.removeCallbacks(nightCheck);
      boolean n = isNight();
      if (n && photos.getVisibility() == View.VISIBLE && !photoSettings.isOpen()) showNight();
      else if (!n && night.getVisibility() == View.VISIBLE) showPhotos(idleSeconds() > 0);
      handler.postDelayed(nightCheck, NIGHT_CHECK_MS);
    }
  };

  private final Runnable settingsHold = () -> {
    settingsHoldPending = false;
    settingsHoldFired = true;
    openPhotoSettings();
  };

  private final Runnable showControls = new Runnable() {
    @Override
    public void run() {
      exitArmed = false;
      handler.removeCallbacks(showControls);
      Log.i(TAG, "Opening kiosk controls");
      new AlertDialog.Builder(MainActivity.this)
          .setTitle("Home HQ")
          .setItems(new String[] {"Open launcher", "Android settings", "Wi-Fi settings", "Refresh HA cards",
              "Photo settings"},
              (dialog, which) -> {
                if (which == 0) openLauncher();
                else if (which == 1) startActivity(new Intent(Settings.ACTION_SETTINGS));
                else if (which == 2) openWifiSettings();
                else if (which == 3) haCards.refresh();
                else openPhotoSettings();
              })
          .setNegativeButton("Back to cards", null).show();
    }
  };

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    applyHomeFlag(getIntent());
    keepNavigationEnabled();
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        | WindowManager.LayoutParams.FLAG_FULLSCREEN);

    SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
    haCards = new HaCards(this, prefs);

    FrameLayout root = new FrameLayout(this);
    root.addView(haCards, new FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    menuButton = new android.widget.Button(this);
    menuButton.setText("Menu");
    menuButton.setAllCaps(false);
    menuButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
    menuButton.setTextColor(Color.WHITE);
    menuButton.setContentDescription("Open kiosk controls");
    menuButton.setPadding(0, 0, 0, 0);
    android.graphics.drawable.GradientDrawable menuBackground = new android.graphics.drawable.GradientDrawable();
    menuBackground.setColor(Color.argb(220, 35, 35, 35));
    menuBackground.setCornerRadius(dp(10));
    menuBackground.setStroke(dp(1), Color.rgb(90, 90, 90));
    menuButton.setBackground(menuBackground);
    menuButton.setOnClickListener(v -> showControls.run());
    FrameLayout.LayoutParams menuPosition = new FrameLayout.LayoutParams(
        dp(72), dp(48), Gravity.BOTTOM | Gravity.LEFT);
    menuPosition.setMargins(dp(12), dp(12), dp(12), dp(12));
    root.addView(menuButton, menuPosition);
    applyMenuButtonFlag(getIntent());
    File photoDir = new File(getFilesDir(), "photos");
    if (!photoDir.isDirectory() && !photoDir.mkdirs()) Log.w(TAG, "Could not create " + photoDir);
    photos = new Slideshow(this, photoDir);
    root.addView(photos, new FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    night = new View(this);
    night.setBackgroundColor(Color.BLACK);
    night.setVisibility(View.GONE);
    root.addView(night, new FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    photoSettings = new PhotoSettings(this, getSharedPreferences(PREFS, MODE_PRIVATE), key -> {
      applyPhotoPrefs();
      if (PREF_EDGE_FADE.equals(key)) photos.reload(); // show the change on the next photo now
    }, this::resetIdle, new PhotoSettings.UploadPage() {
      @Override
      public String url() {
        String ip = Slideshow.wifiAddress();
        return photoServer == null || ip == null ? null : "http://" + ip + ":" + PhotoServer.PORT + "/";
      }

      @Override
      public String unavailableReason() {
        return photoServer == null ? "The photo page is off. Set a PIN to turn it on (see the kiosk README)."
            : "Connect the frame to Wi-Fi to add photos from your phone.";
      }
    });
    root.addView(photoSettings, new FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    applyPhotoFlags(getIntent());
    applyHaFlags(getIntent());
    if (isNight()) showNight(); // a restart at night stays dark
    else showPhotos(idleSeconds() > 0); // start on the photos
    setContentView(root);

    @SuppressWarnings("deprecation")
    IntentFilter connectivity = new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION);
    connectivity.addAction(Intent.ACTION_TIME_CHANGED); // network time arrived after a power cut
    registerReceiver(networkChange, connectivity);
  }

  @Override
  protected void onResume() {
    super.onResume();
    NavigationService.setDashboardVisible(true);
    haCards.start();
    resetIdle();
    nightCheck.run();
  }

  @Override
  protected void onPause() {
    cancelExit();
    handler.removeCallbacks(idle);
    handler.removeCallbacks(nightCheck);
    NavigationService.setDashboardVisible(false);
    haCards.stop();
    super.onPause();
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    applyHomeFlag(intent);
    applyMenuButtonFlag(intent);
    applyPhotoFlags(intent);
    applyHaFlags(intent);
  }

  /** Saves the Home Assistant base URL / token from adb extras, for every later launch. */
  private void applyHaFlags(Intent intent) {
    if (intent == null) return;
    SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
    SharedPreferences.Editor edit = prefs.edit();
    boolean changed = false;
    if (intent.hasExtra(HaCards.PREF_HA_URL)) {
      edit.putString(HaCards.PREF_HA_URL, intent.getStringExtra(HaCards.PREF_HA_URL));
      changed = true;
    }
    if (intent.hasExtra(HaCards.PREF_HA_TOKEN)) {
      edit.putString(HaCards.PREF_HA_TOKEN, intent.getStringExtra(HaCards.PREF_HA_TOKEN));
      changed = true;
      Log.i(TAG, "Saved Home Assistant token"); // never log the token itself
    }
    if (changed) {
      edit.apply();
      if (haCards != null) haCards.refresh();
    }
  }

  private int dp(float v) {
    return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
  }

  private boolean wifiConnected() {
    ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
    @SuppressWarnings("deprecation")
    NetworkInfo n = cm != null ? cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI) : null;
    return n != null && n.isConnected();
  }

  private void openWifiSettings() {
    try {
      startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
    } catch (Exception e) {
      Log.w(TAG, "No Wi-Fi settings screen, opening Settings", e);
      startActivity(new Intent(Settings.ACTION_SETTINGS));
    }
  }

  /**
   * Some frames (PF1007L) run a vendor BackgroundManagerService that drops the navigation service
   * after the kiosk is updated or force-stopped, leaving no way back from Settings. If the owner
   * opted in by granting WRITE_SECURE_SETTINGS, put the service back on the enabled list:
   *   adb shell pm grant com.wesbos.homehq android.permission.WRITE_SECURE_SETTINGS
   * Android 6 also leaves the service listed but unbound after the kiosk's process is killed (the
   * Denver PFF-1015's low-RAM mode kills it on every app switch), so rebind it if it isn't running.
   */
  private void keepNavigationEnabled() {
    if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) return;
    String cur = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
    String others = withoutNavigation(cur);
    if (!isNavigationListed(cur)) {
      setNavigationServices(others.isEmpty() ? navigationService() : others + ":" + navigationService());
      Log.i(TAG, "Re-enabled navigation service");
      return;
    }
    // Some firmware keeps the selected service but resets only the master switch at boot.
    int enabled = Settings.Secure.getInt(getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
    if (enabled != 1) {
      setAccessibilityEnabled();
      return;
    }
    handler.postDelayed(() -> {
      if (NavigationService.isConnected()) return;
      // Writing the same list doesn't notify Android, so take the service off and put it back.
      setNavigationServices(others);
      rebindHandler.postDelayed(() -> setNavigationServices(cur), NAV_REBIND_MS);
      Log.i(TAG, "Navigation service listed but not running, rebinding");
    }, NAV_CHECK_MS);
  }

  private String navigationService() {
    return getPackageName() + "/" + NavigationService.class.getName();
  }

  private boolean isNavigationEntry(String entry) {
    return new ComponentName(this, NavigationService.class).equals(ComponentName.unflattenFromString(entry));
  }

  private boolean isNavigationListed(String services) {
    if (services == null) return false;
    for (String entry : services.split(":")) {
      if (isNavigationEntry(entry)) return true;
    }
    return false;
  }

  /** The enabled services list without the navigation service. */
  private String withoutNavigation(String services) {
    if (services == null) return "";
    StringBuilder rest = new StringBuilder();
    for (String entry : services.split(":")) {
      if (entry.isEmpty() || isNavigationEntry(entry)) continue;
      if (rest.length() > 0) rest.append(':');
      rest.append(entry);
    }
    return rest.toString();
  }

  private void setNavigationServices(String services) {
    try {
      Settings.Secure.putString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, services);
      if (Settings.Secure.getInt(getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
        Settings.Secure.putString(getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, "1");
      }
    } catch (SecurityException e) {
      Log.w(TAG, "Could not update navigation service", e);
    }
  }

  /** Master switch only: a correct services list is left untouched. */
  private void setAccessibilityEnabled() {
    try {
      Settings.Secure.putString(getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, "1");
    } catch (SecurityException e) {
      Log.w(TAG, "Could not update accessibility master switch", e);
    }
  }

  private void openLauncher() {
    Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
    for (ResolveInfo info : getPackageManager().queryIntentActivities(home, 0)) {
      String pkg = info.activityInfo.packageName;
      if (pkg.equals(getPackageName()) || pkg.equals("com.android.settings")) continue;
      startActivity(new Intent(home).setComponent(new ComponentName(pkg, info.activityInfo.name)));
      return;
    }
    startActivity(new Intent(Settings.ACTION_SETTINGS));
  }

  @Override
  protected void onDestroy() {
    unregisterReceiver(networkChange);
    handler.removeCallbacksAndMessages(null);
    photos.stop();
    if (photoServer != null) photoServer.stop();
    if (haCards != null) haCards.stop();
    super.onDestroy();
  }

  /** A saved opt-in for panels where the two-finger gesture is unreliable. */
  private void applyMenuButtonFlag(Intent intent) {
    if (intent != null && intent.hasExtra(PREF_MENU_BUTTON)) {
      getSharedPreferences(PREFS, MODE_PRIVATE).edit()
          .putBoolean(PREF_MENU_BUTTON, intent.getBooleanExtra(PREF_MENU_BUTTON, false)).apply();
    }
    menuButton.setVisibility(getSharedPreferences(PREFS, MODE_PRIVATE)
        .getBoolean(PREF_MENU_BUTTON, false) ? View.VISIBLE : View.GONE);
  }

  /** Saves photo settings from adb extras, then (re)starts the photo page with the saved PIN. */
  private void applyPhotoFlags(Intent intent) {
    SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
    SharedPreferences.Editor edit = prefs.edit();
    boolean pinChanged = false;
    if (intent != null && intent.hasExtra(PREF_PIN)) {
      String pin = intent.getStringExtra(PREF_PIN);
      if (pin == null || pin.isEmpty()) {
        edit.remove(PREF_PIN);
        pinChanged = true;
      } else if (pin.length() >= MIN_PIN_LENGTH) {
        edit.putString(PREF_PIN, pin);
        pinChanged = true;
      } else {
        Log.w(TAG, "Photo PIN not saved: use at least " + MIN_PIN_LENGTH + " characters");
      }
    }
    if (intent != null && intent.hasExtra(PREF_IDLE)) edit.putInt(PREF_IDLE, Math.max(0, intent.getIntExtra(PREF_IDLE, DEFAULT_IDLE_S)));
    if (intent != null && intent.hasExtra(PREF_SLIDE)) edit.putInt(PREF_SLIDE, intent.getIntExtra(PREF_SLIDE, DEFAULT_SLIDE_S));
    if (intent != null && intent.hasExtra(PREF_LAYOUT)) edit.putString(PREF_LAYOUT, intent.getStringExtra(PREF_LAYOUT));
    if (intent != null && intent.hasExtra(PREF_EDGE_FADE)) edit.putInt(PREF_EDGE_FADE, intent.getIntExtra(PREF_EDGE_FADE, 0));
    if (intent != null && intent.hasExtra(PREF_BG_DIM)) edit.putInt(PREF_BG_DIM, intent.getIntExtra(PREF_BG_DIM, DEFAULT_BG_DIM));
    if (intent != null && intent.hasExtra(PREF_CLOCK)) edit.putBoolean(PREF_CLOCK, intent.getBooleanExtra(PREF_CLOCK, true));
    if (intent != null && intent.hasExtra(PREF_SWIPE)) edit.putBoolean(PREF_SWIPE, intent.getBooleanExtra(PREF_SWIPE, true));
    if (intent != null && intent.hasExtra(PREF_NIGHT)) edit.putBoolean(PREF_NIGHT, intent.getBooleanExtra(PREF_NIGHT, true));
    if (intent != null && intent.hasExtra(PREF_NIGHT_START)) edit.putInt(PREF_NIGHT_START, minuteOfDay(intent.getIntExtra(PREF_NIGHT_START, DEFAULT_NIGHT_START)));
    if (intent != null && intent.hasExtra(PREF_NIGHT_END)) edit.putInt(PREF_NIGHT_END, minuteOfDay(intent.getIntExtra(PREF_NIGHT_END, DEFAULT_NIGHT_END)));
    edit.apply();
    applyPhotoPrefs();
    if (pinChanged || photoServer == null) {
      if (photoServer != null) photoServer.stop();
      photoServer = null;
      String pin = prefs.getString(PREF_PIN, null);
      if (pin != null) {
        photoServer = new PhotoServer(photos.dir(), pin, readRaw(R.raw.photos), () -> handler.post(photos::reload));
        photoServer.start();
      }
    }
    updatePhotoHint();
    resetIdle();
  }

  /** Applies the saved look and timing of the photos (from adb extras or the settings panel). */
  private void applyPhotoPrefs() {
    SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
    photos.setSlideMs(prefs.getInt(PREF_SLIDE, DEFAULT_SLIDE_S) * 1000L);
    photos.setStrip("strip".equals(prefs.getString(PREF_LAYOUT, "single")));
    photos.setEdgeFade(prefs.getInt(PREF_EDGE_FADE, 0));
    photos.setBackdropDim(prefs.getInt(PREF_BG_DIM, DEFAULT_BG_DIM));
    photos.setClockShown(prefs.getBoolean(PREF_CLOCK, true));
    if (night != null) handler.post(nightCheck); // a changed night time applies straight away
  }

  static int minuteOfDay(int m) {
    return ((m % (24 * 60)) + 24 * 60) % (24 * 60);
  }

  /** Shared with PhotoServer, which serves uploaded/stored photo files over HTTP. */
  static String mimeFor(String path) {
    String p = path.toLowerCase(Locale.ROOT);
    if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html";
    if (p.endsWith(".js") || p.endsWith(".mjs")) return "text/javascript";
    if (p.endsWith(".css")) return "text/css";
    if (p.endsWith(".json")) return "application/json";
    if (p.endsWith(".svg")) return "image/svg+xml";
    if (p.endsWith(".png")) return "image/png";
    if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
    if (p.endsWith(".webp")) return "image/webp";
    if (p.endsWith(".gif")) return "image/gif";
    if (p.endsWith(".woff2")) return "font/woff2";
    if (p.endsWith(".txt")) return "text/plain";
    return "application/octet-stream";
  }

  /** Whether now is inside the night hours; the hours may run past midnight. */
  private boolean isNight() {
    SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
    if (!prefs.getBoolean(PREF_NIGHT, true)) return false;
    int start = prefs.getInt(PREF_NIGHT_START, DEFAULT_NIGHT_START);
    int end = prefs.getInt(PREF_NIGHT_END, DEFAULT_NIGHT_END);
    Calendar c = Calendar.getInstance();
    int now = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
    if (start == end) return false;
    return start < end ? now >= start && now < end : now >= start || now < end;
  }

  /** The black, dimmed screen. Touch keeps working, since the screen never sleeps. */
  private void showNight() {
    handler.removeCallbacks(idle);
    if (night.getVisibility() != View.VISIBLE) Log.i(TAG, "Night: screen dark");
    cancelExit();
    photos.stop();
    photos.setVisibility(View.GONE);
    night.setVisibility(View.VISIBLE);
    setBrightness(0f); // the lowest level the frame allows (1 of 255), not fully off
  }

  private void hideNight() {
    if (night.getVisibility() != View.VISIBLE) return;
    Log.i(TAG, "Night: screen on");
    night.setVisibility(View.GONE);
    setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE);
  }

  private void setBrightness(float b) {
    WindowManager.LayoutParams lp = getWindow().getAttributes();
    if (lp.screenBrightness == b) return;
    lp.screenBrightness = b;
    getWindow().setAttributes(lp);
  }

  private void openPhotoSettings() {
    Log.i(TAG, "Opening photo settings");
    handler.removeCallbacks(idle);
    photoSettings.open();
  }

  /** A touch on the photos that ended without a hold: a sideways swipe changes the photo, a tap shows the cards. */
  private void photoGesture(float dx, float dy) {
    if (!getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_SWIPE, true)) {
      showPhotos(false);
      return;
    }
    if (Math.abs(dx) > SWIPE_MIN_PX && Math.abs(dx) > 1.5f * Math.abs(dy)) {
      photos.swipe(dx < 0 ? 1 : -1);
    } else if (Math.hypot(dx, dy) <= SETTINGS_SLOP_PX) {
      showPhotos(false);
    } // other moves (mostly vertical) do nothing
  }

  private void cancelSettingsHold() {
    settingsHoldPending = false;
    handler.removeCallbacks(settingsHold);
  }

  private int idleSeconds() {
    return getSharedPreferences(PREFS, MODE_PRIVATE).getInt(PREF_IDLE, DEFAULT_IDLE_S);
  }

  private void updatePhotoHint() {
    if (photos == null) return;
    String ip = Slideshow.wifiAddress();
    if (photoServer == null) photos.setServerHint("Set a PIN to turn on the photo page (see the kiosk README).");
    else if (ip == null) photos.setServerHint("Connect the frame to Wi-Fi to add photos from a browser.");
    else photos.setServerHint("Add some from a browser on your home network:\nhttp://" + ip + ":" + PhotoServer.PORT + "/");
  }

  private void showPhotos(boolean show) {
    handler.removeCallbacks(idle);
    hideNight();
    if (show) {
      cancelExit();
      photos.setVisibility(View.VISIBLE);
      photos.start();
    } else {
      photos.stop();
      photos.setVisibility(View.GONE);
    }
  }

  private void resetIdle() {
    handler.removeCallbacks(idle);
    if (photoSettings != null && photoSettings.isOpen()) return; // the panel closes itself first
    int s = idleSeconds();
    if (s <= 0 && isNight()) s = DEFAULT_IDLE_S; // with the slideshow off, still go dark at night
    if (s > 0 && photos != null && photos.getVisibility() != View.VISIBLE
        && (night == null || night.getVisibility() != View.VISIBLE)) handler.postDelayed(idle, s * 1000L);
  }

  private byte[] readRaw(int id) {
    try (InputStream in = getResources().openRawResource(id)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      int n;
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
      return out.toByteArray();
    } catch (IOException e) {
      return new byte[0];
    }
  }

  /** Turns the Home alias on or off. The shell can't enable a component of a release app. */
  private void applyHomeFlag(Intent intent) {
    if (intent == null || !intent.hasExtra("home")) return;
    boolean home = intent.getBooleanExtra("home", false);
    getPackageManager().setComponentEnabledSetting(new ComponentName(this, getPackageName() + ".Home"),
        home ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
        PackageManager.DONT_KILL_APP);
    Log.i(TAG, "Home alias " + (home ? "on" : "off"));
  }

  /** Watches for the two-finger exit hold; touches still reach the cards normally otherwise. */
  @Override
  public boolean dispatchTouchEvent(MotionEvent e) {
    if (photoSettings.isOpen() && !swallowGesture) return super.dispatchTouchEvent(e);
    // A touch on the dark screen shows the cards; the rest of that touch goes nowhere.
    if (e.getActionMasked() == MotionEvent.ACTION_DOWN && night.getVisibility() == View.VISIBLE) {
      nightGesture = true;
      showPhotos(false);
    }
    if (nightGesture) {
      if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
        nightGesture = false;
        resetIdle();
      }
      return true;
    }
    if (e.getActionMasked() == MotionEvent.ACTION_DOWN && photos.getVisibility() == View.VISIBLE) {
      swallowGesture = true;
      settingsHoldFired = false;
      settingsHoldPending = true;
      holdX = e.getX();
      holdY = e.getY();
      handler.postDelayed(settingsHold, SETTINGS_HOLD_MS);
    }
    if (swallowGesture) {
      switch (e.getActionMasked()) {
        case MotionEvent.ACTION_MOVE:
          if (settingsHoldPending && Math.hypot(e.getX() - holdX, e.getY() - holdY) > SETTINGS_SLOP_PX) {
            cancelSettingsHold();
          }
          break;
        case MotionEvent.ACTION_POINTER_DOWN:
          cancelSettingsHold();
          break;
        case MotionEvent.ACTION_UP:
          cancelSettingsHold();
          swallowGesture = false;
          if (!settingsHoldFired) photoGesture(e.getX() - holdX, e.getY() - holdY);
          resetIdle();
          break;
        case MotionEvent.ACTION_CANCEL:
          cancelSettingsHold();
          swallowGesture = false;
          resetIdle();
          break;
        default:
          break;
      }
      return true;
    }
    resetIdle();
    switch (e.getActionMasked()) {
      case MotionEvent.ACTION_POINTER_DOWN:
        if (e.getPointerCount() == 2) {
          for (int i = 0; i < 2; i++) {
            exitIds[i] = e.getPointerId(i);
            exitX[i] = e.getX(i);
            exitY[i] = e.getY(i);
          }
          exitArmed = true;
          handler.removeCallbacks(showControls);
          handler.postDelayed(showControls, EXIT_HOLD_MS);
        } else {
          cancelExit(); // 3+ fingers
        }
        break;
      case MotionEvent.ACTION_MOVE:
        if (exitArmed) {
          for (int i = 0; i < 2; i++) {
            int idx = e.findPointerIndex(exitIds[i]);
            if (idx < 0 || Math.hypot(e.getX(idx) - exitX[i], e.getY(idx) - exitY[i]) > EXIT_SLOP_PX) {
              cancelExit();
              break;
            }
          }
        }
        break;
      case MotionEvent.ACTION_POINTER_UP:
      case MotionEvent.ACTION_UP:
      case MotionEvent.ACTION_CANCEL:
        cancelExit();
        break;
      default:
        break;
    }
    return super.dispatchTouchEvent(e);
  }

  private void cancelExit() {
    if (!exitArmed) return;
    exitArmed = false;
    handler.removeCallbacks(showControls);
  }

  @Override
  public void onWindowFocusChanged(boolean hasFocus) {
    super.onWindowFocusChanged(hasFocus);
    if (hasFocus) hideSystemUi();
  }

  private void hideSystemUi() {
    getWindow().getDecorView().setSystemUiVisibility(
        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
  }
}
