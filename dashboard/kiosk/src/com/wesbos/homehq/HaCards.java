package com.wesbos.homehq;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Native Home Assistant control cards, replacing the old WebView dashboard. Styled as tiles
 * (icon badge + state-coloured background, like the HA app's own tile cards) rather than plain
 * buttons. Talks straight to the HA REST API (no browser, no remote dashboard to host).
 *
 * Set the HA base URL and a long-lived access token once, saved for every later launch:
 *   adb shell am start -n com.wesbos.homehq/.MainActivity --es ha_url http://192.168.0.240 --es ha_token <token>
 *
 * Devices are hardcoded below (the addXxxCard calls in build()) rather than discovered, since
 * this frame only ever controls the same five things.
 */
public class HaCards extends FrameLayout {
  private static final String TAG = "HomeHQ-HA";
  static final String PREFS = "kiosk";
  static final String PREF_HA_URL = "ha_url";
  static final String PREF_HA_TOKEN = "ha_token";
  static final String DEFAULT_HA_URL = "http://192.168.0.240";
  private static final long POLL_MS = 8000;
  private static final int CONNECT_TIMEOUT_MS = 5000;
  private static final int READ_TIMEOUT_MS = 5000;

  // Ceiling fan has no named presets (preset_modes: null) on this install, just a raw
  // percentage (percentage_step: 1.0); the SeekBar reports 0-100 directly.
  private static final String[] AC_MODES = {"cool", "dry", "fan_only", "auto", "heat"};
  private static final String[] AC_MODE_ICONS = {"\u2744", "\uD83D\uDCA7", "\uD83C\uDF00", "\uD83D\uDD04", "\uD83D\uDD25"};
  private static final String[] AC_FAN_MODES = {"auto", "low", "medium", "high"};
  private static final String[] AC_FAN_LABELS = {"Auto", "Low", "Med", "High"};

  // Palette: dark app background, warm "on" tiles (like HA's own light tile cards), dark "off"
  // tiles, and a separate near-black climate card that stays dark regardless of state.
  private static final int BG = Color.rgb(15, 15, 17);
  private static final int TILE_ON_BG = Color.rgb(237, 228, 211);
  private static final int TILE_ON_FG = Color.rgb(30, 28, 25);
  private static final int TILE_OFF_BG = Color.rgb(40, 40, 43);
  private static final int TILE_OFF_FG = Color.rgb(235, 235, 235);
  private static final int BADGE_ON = Color.rgb(245, 197, 107);
  private static final int BADGE_OFF = Color.rgb(75, 75, 78);
  private static final int MUTED = Color.rgb(150, 150, 150);
  private static final int CLIMATE_BG = Color.rgb(26, 26, 29);
  private static final int CHIP_BG = Color.rgb(46, 46, 50);
  private static final int CHIP_ACTIVE = Color.rgb(41, 121, 255);

  private final SharedPreferences prefs;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final List<Card> cards = new ArrayList<>();
  private TextView status;
  private boolean started;

  private final Runnable pollTick = new Runnable() {
    @Override
    public void run() {
      poll();
      handler.postDelayed(this, POLL_MS);
    }
  };

  public HaCards(Context ctx, SharedPreferences prefs) {
    super(ctx);
    this.prefs = prefs;
    setBackgroundColor(BG);
    build();
  }

  private int dp(float v) {
    return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
  }

  private void build() {
    ScrollView scroll = new ScrollView(getContext());
    LinearLayout outer = new LinearLayout(getContext());
    outer.setOrientation(LinearLayout.VERTICAL);
    outer.setPadding(dp(20), dp(16), dp(20), dp(16));

    status = new TextView(getContext());
    status.setTextColor(MUTED);
    status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
    status.setPadding(0, 0, 0, dp(10));
    outer.addView(status);

    LinearLayout columns = new LinearLayout(getContext());
    columns.setOrientation(LinearLayout.HORIZONTAL);
    outer.addView(columns, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

    LinearLayout left = new LinearLayout(getContext());
    left.setOrientation(LinearLayout.VERTICAL);
    columns.addView(left, weighted(1f, dp(12)));

    LinearLayout right = new LinearLayout(getContext());
    right.setOrientation(LinearLayout.VERTICAL);
    columns.addView(right, weighted(1.1f, 0));

    LinearLayout row1 = new LinearLayout(getContext());
    row1.setOrientation(LinearLayout.HORIZONTAL);
    left.addView(row1, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    addToggleTile(row1, "Tube Light", "\uD83D\uDCA1", "switch.room_switch_switch_2", "switch", true);
    addToggleTile(row1, "Air Bed", "\uD83D\uDECF", "switch.room_switch_switch_3", "switch", false);

    LinearLayout row2 = new LinearLayout(getContext());
    row2.setOrientation(LinearLayout.HORIZONTAL);
    left.addView(row2, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    addToggleTile(row2, "AC Plug", "\uD83D\uDD0C", "switch.bedroom_ac_plug", "switch", true);
    View spacer = new View(getContext());
    row2.addView(spacer, weighted(1f, dp(12)));

    addFanCard(left, "Ceiling Fan", "fan.room_fan_room_fan");
    addAcCard(right, "Panasonic AC", "climate.bedroom_panasonic_ac_panasonic_ac");

    scroll.addView(outer, new ScrollView.LayoutParams(
        ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
    addView(scroll, new FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
  }

  private LinearLayout.LayoutParams weighted(float weight, int rightMargin) {
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight);
    lp.rightMargin = rightMargin;
    return lp;
  }

  // ---- shared tile/card chrome ------------------------------------------------------------

  private GradientDrawable roundedBg(int color, int radiusDp) {
    GradientDrawable d = new GradientDrawable();
    d.setColor(color);
    d.setCornerRadius(dp(radiusDp));
    return d;
  }

  private TextView badge(String emoji, int bgColor) {
    TextView b = new TextView(getContext());
    b.setText(emoji);
    b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
    b.setGravity(Gravity.CENTER);
    b.setBackground(roundedBg(bgColor, 28));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(48));
    lp.bottomMargin = dp(10);
    b.setLayoutParams(lp);
    return b;
  }

  // ---- simple on/off tiles (Tube Light, Air Bed, AC Plug) ---------------------------------

  private void addToggleTile(LinearLayout parent, String title, String emoji, String entityId,
      String domain, boolean marginRight) {
    LinearLayout tile = new LinearLayout(getContext());
    tile.setOrientation(LinearLayout.VERTICAL);
    tile.setPadding(dp(16), dp(16), dp(16), dp(14));
    tile.setClickable(true);
    tile.setFocusable(true);

    TextView icon = badge(emoji, BADGE_OFF);
    tile.addView(icon);
    TextView label = new TextView(getContext());
    label.setText(title);
    label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
    label.setTypeface(label.getTypeface(), android.graphics.Typeface.BOLD);
    tile.addView(label);
    TextView stateText = new TextView(getContext());
    stateText.setText("...");
    stateText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    stateText.setPadding(0, dp(4), 0, 0);
    tile.addView(stateText);

    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    if (marginRight) lp.rightMargin = dp(12);
    lp.bottomMargin = dp(12);
    parent.addView(tile, lp);

    ToggleCard c = new ToggleCard(entityId, domain, tile, icon, label, stateText);
    tile.setOnClickListener(v -> callService(domain, c.isOn ? "turn_off" : "turn_on", entityId, null));
    cards.add(c);
  }

  private class ToggleCard implements Card {
    final String entityId, domain;
    final LinearLayout tile;
    final TextView icon, label, stateText;
    boolean isOn;

    ToggleCard(String entityId, String domain, LinearLayout tile, TextView icon, TextView label, TextView stateText) {
      this.entityId = entityId;
      this.domain = domain;
      this.tile = tile;
      this.icon = icon;
      this.label = label;
      this.stateText = stateText;
    }

    @Override
    public String entityId() { return entityId; }

    @Override
    public void applyState(JSONObject state) {
      isOn = "on".equals(state.optString("state"));
      paint();
      stateText.setText(isOn ? "On" : "Off");
    }

    @Override
    public void applyUnknown() {
      stateText.setText("?");
    }

    private void paint() {
      tile.setBackground(roundedBg(isOn ? TILE_ON_BG : TILE_OFF_BG, 16));
      int fg = isOn ? TILE_ON_FG : TILE_OFF_FG;
      label.setTextColor(fg);
      stateText.setTextColor(isOn ? Color.rgb(90, 85, 70) : MUTED);
      icon.setBackground(roundedBg(isOn ? BADGE_ON : BADGE_OFF, 28));
    }
  }

  // ---- ceiling fan: wide card, power + slider ---------------------------------------------

  private void addFanCard(LinearLayout parent, String title, String entityId) {
    LinearLayout card = new LinearLayout(getContext());
    card.setOrientation(LinearLayout.VERTICAL);
    card.setBackground(roundedBg(TILE_OFF_BG, 16));
    card.setPadding(dp(16), dp(14), dp(16), dp(14));
    LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    cardLp.bottomMargin = dp(12);
    parent.addView(card, cardLp);

    LinearLayout header = new LinearLayout(getContext());
    header.setOrientation(LinearLayout.HORIZONTAL);
    header.setGravity(Gravity.CENTER_VERTICAL);
    card.addView(header, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

    TextView icon = badge("\uD83C\uDF00", BADGE_OFF);
    ((LinearLayout.LayoutParams) icon.getLayoutParams()).bottomMargin = 0;
    ((LinearLayout.LayoutParams) icon.getLayoutParams()).rightMargin = dp(12);
    header.addView(icon);

    LinearLayout titleCol = new LinearLayout(getContext());
    titleCol.setOrientation(LinearLayout.VERTICAL);
    header.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
    TextView label = new TextView(getContext());
    label.setText(title);
    label.setTextColor(TILE_OFF_FG);
    label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
    label.setTypeface(label.getTypeface(), android.graphics.Typeface.BOLD);
    titleCol.addView(label);
    TextView stateText = new TextView(getContext());
    stateText.setText("...");
    stateText.setTextColor(MUTED);
    stateText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    titleCol.addView(stateText);

    TextView power = new TextView(getContext());
    power.setText("\u26A1");
    power.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
    power.setGravity(Gravity.CENTER);
    power.setTextColor(Color.WHITE);
    power.setBackground(roundedBg(CHIP_BG, 24));
    power.setClickable(true);
    LinearLayout.LayoutParams powerLp = new LinearLayout.LayoutParams(dp(44), dp(44));
    header.addView(power, powerLp);

    SeekBar seek = new SeekBar(getContext());
    seek.setMax(100);
    LinearLayout.LayoutParams seekLp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    seekLp.topMargin = dp(10);
    card.addView(seek, seekLp);

    FanCard c = new FanCard(entityId, card, icon, stateText, power, seek);
    power.setOnClickListener(v -> callService("fan", c.isOn ? "turn_off" : "turn_on", entityId, null));
    seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) { }

      @Override public void onStartTrackingTouch(SeekBar s) { c.userDragging = true; }

      @Override public void onStopTrackingTouch(SeekBar s) {
        c.userDragging = false;
        int pct = s.getProgress();
        if (pct == 0) {
          callService("fan", "turn_off", entityId, null);
        } else {
          JSONObject body = new JSONObject();
          try { body.put("percentage", pct); } catch (JSONException ignored) { }
          callService("fan", "set_percentage", entityId, body);
        }
      }
    });
    cards.add(c);
  }

  private class FanCard implements Card {
    final String entityId;
    final LinearLayout card;
    final TextView icon, stateText, power;
    final SeekBar seek;
    boolean isOn;
    boolean userDragging;

    FanCard(String entityId, LinearLayout card, TextView icon, TextView stateText, TextView power, SeekBar seek) {
      this.entityId = entityId;
      this.card = card;
      this.icon = icon;
      this.stateText = stateText;
      this.power = power;
      this.seek = seek;
    }

    @Override
    public String entityId() { return entityId; }

    @Override
    public void applyState(JSONObject state) {
      isOn = "on".equals(state.optString("state"));
      card.setBackground(roundedBg(isOn ? TILE_ON_BG : TILE_OFF_BG, 16));
      icon.setBackground(roundedBg(isOn ? BADGE_ON : BADGE_OFF, 28));
      power.setBackground(roundedBg(isOn ? CHIP_ACTIVE : CHIP_BG, 24));
      JSONObject attrs = state.optJSONObject("attributes");
      int pct = attrs != null ? attrs.optInt("percentage", 0) : 0;
      stateText.setText(isOn ? ("On \u2014 " + pct + "%") : "Off");
      if (!userDragging) seek.setProgress(isOn ? pct : 0);
    }

    @Override
    public void applyUnknown() {
      stateText.setText("?");
    }
  }

  // ---- Panasonic AC: dark climate card -----------------------------------------------------

  private void addAcCard(LinearLayout parent, String title, String entityId) {
    LinearLayout card = new LinearLayout(getContext());
    card.setOrientation(LinearLayout.VERTICAL);
    card.setBackground(roundedBg(CLIMATE_BG, 20));
    card.setPadding(dp(20), dp(18), dp(20), dp(18));
    parent.addView(card, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

    TextView titleView = new TextView(getContext());
    titleView.setText(title);
    titleView.setTextColor(Color.WHITE);
    titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
    titleView.setTypeface(titleView.getTypeface(), android.graphics.Typeface.BOLD);
    card.addView(titleView);

    // Centre block: a ring (decorative, not a drag control) with the mode + temperature inside.
    FrameLayout ringFrame = new FrameLayout(getContext());
    LinearLayout.LayoutParams ringLp = new LinearLayout.LayoutParams(dp(220), dp(220));
    ringLp.gravity = Gravity.CENTER_HORIZONTAL;
    ringLp.topMargin = dp(16);
    ringLp.bottomMargin = dp(16);
    card.addView(ringFrame, ringLp);

    GradientDrawable donut = new GradientDrawable();
    donut.setShape(GradientDrawable.OVAL);
    // A true ring (setInnerRadius/setInnerRadiusRatio) needs API 29+; this frame is API 27,
    // so use a plain filled disc behind the temperature instead of a progress ring.
    donut.setColor(Color.rgb(38, 38, 42));
    View ring = new View(getContext());
    ring.setBackground(donut);
    ringFrame.addView(ring, new FrameLayout.LayoutParams(dp(220), dp(220)));

    LinearLayout ringCenter = new LinearLayout(getContext());
    ringCenter.setOrientation(LinearLayout.VERTICAL);
    ringCenter.setGravity(Gravity.CENTER);
    ringFrame.addView(ringCenter, new FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    TextView modeText = new TextView(getContext());
    modeText.setText("Off");
    modeText.setTextColor(MUTED);
    modeText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
    modeText.setGravity(Gravity.CENTER);
    ringCenter.addView(modeText);
    TextView tempView = new TextView(getContext());
    tempView.setText("24\u00b0");
    tempView.setTextColor(Color.WHITE);
    tempView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 48);
    tempView.setGravity(Gravity.CENTER);
    ringCenter.addView(tempView);
    LinearLayout stepRow = new LinearLayout(getContext());
    stepRow.setOrientation(LinearLayout.HORIZONTAL);
    stepRow.setGravity(Gravity.CENTER);
    ringCenter.addView(stepRow, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    TextView minus = chip("\u2212");
    TextView plus = chip("+");
    LinearLayout.LayoutParams stepLp = new LinearLayout.LayoutParams(dp(40), dp(40));
    stepLp.leftMargin = dp(8);
    stepLp.rightMargin = dp(8);
    stepLp.topMargin = dp(6);
    stepRow.addView(minus, stepLp);
    stepRow.addView(plus, stepLp);

    LinearLayout modeRow = new LinearLayout(getContext());
    modeRow.setOrientation(LinearLayout.HORIZONTAL);
    modeRow.setGravity(Gravity.CENTER);
    card.addView(modeRow, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    TextView[] modeChips = new TextView[AC_MODES.length];
    for (int i = 0; i < AC_MODES.length; i++) {
      modeChips[i] = chip(AC_MODE_ICONS[i]);
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(48));
      lp.rightMargin = dp(10);
      modeRow.addView(modeChips[i], lp);
    }
    TextView power = new TextView(getContext());
    power.setText("\u26A1");
    power.setTextColor(Color.WHITE);
    power.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
    power.setGravity(Gravity.CENTER);
    power.setBackground(roundedBg(CHIP_BG, 24));
    power.setClickable(true);
    modeRow.addView(power, new LinearLayout.LayoutParams(dp(48), dp(48)));

    LinearLayout fanRow = new LinearLayout(getContext());
    fanRow.setOrientation(LinearLayout.HORIZONTAL);
    fanRow.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams fanRowLp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    fanRowLp.topMargin = dp(12);
    card.addView(fanRow, fanRowLp);
    TextView[] fanChips = new TextView[AC_FAN_MODES.length];
    for (int i = 0; i < AC_FAN_MODES.length; i++) {
      fanChips[i] = chip(AC_FAN_LABELS[i]);
      fanChips[i].setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36));
      lp.rightMargin = dp(8);
      lp.leftMargin = dp(2);
      fanChips[i].setPadding(dp(14), 0, dp(14), 0);
      fanRow.addView(fanChips[i], lp);
    }

    AcCard c = new AcCard(entityId, modeText, tempView, modeChips, power, fanChips);
    power.setOnClickListener(v -> setHvacMode(entityId, c.isOn ? "off" : (c.lastMode != null ? c.lastMode : "cool")));
    minus.setOnClickListener(v -> c.nudgeTemp(-1));
    plus.setOnClickListener(v -> c.nudgeTemp(1));
    for (int i = 0; i < AC_MODES.length; i++) {
      String mode = AC_MODES[i];
      modeChips[i].setOnClickListener(v -> setHvacMode(entityId, mode));
    }
    for (int i = 0; i < AC_FAN_MODES.length; i++) {
      String fanMode = AC_FAN_MODES[i];
      fanChips[i].setOnClickListener(v -> {
        JSONObject body = new JSONObject();
        try { body.put("fan_mode", fanMode); } catch (JSONException ignored) { }
        callService("climate", "set_fan_mode", entityId, body);
      });
    }
    cards.add(c);
  }

  private TextView chip(String text) {
    TextView t = new TextView(getContext());
    t.setText(text);
    t.setTextColor(Color.WHITE);
    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
    t.setGravity(Gravity.CENTER);
    t.setBackground(roundedBg(CHIP_BG, 24));
    t.setClickable(true);
    return t;
  }

  private void setHvacMode(String entityId, String mode) {
    JSONObject body = new JSONObject();
    try { body.put("hvac_mode", mode); } catch (JSONException ignored) { }
    callService("climate", "set_hvac_mode", entityId, body);
  }

  private class AcCard implements Card {
    final String entityId;
    final TextView modeText, tempView, power;
    final TextView[] modeChips, fanChips;
    boolean isOn;
    String lastMode;
    int temp = 24;

    AcCard(String entityId, TextView modeText, TextView tempView, TextView[] modeChips, TextView power, TextView[] fanChips) {
      this.entityId = entityId;
      this.modeText = modeText;
      this.tempView = tempView;
      this.modeChips = modeChips;
      this.power = power;
      this.fanChips = fanChips;
    }

    @Override
    public String entityId() { return entityId; }

    void nudgeTemp(int delta) {
      int newTemp = Math.max(16, Math.min(30, temp + delta));
      if (newTemp == temp) return;
      temp = newTemp;
      tempView.setText(temp + "\u00b0");
      JSONObject body = new JSONObject();
      try { body.put("temperature", temp); } catch (JSONException ignored) { }
      callService("climate", "set_temperature", entityId, body);
    }

    @Override
    public void applyState(JSONObject state) {
      String hvac = state.optString("state", "off");
      isOn = !"off".equals(hvac);
      if (isOn) lastMode = hvac;
      modeText.setText(isOn ? capitalize(hvac) : "Off");
      power.setBackground(roundedBg(isOn ? CHIP_ACTIVE : CHIP_BG, 24));
      JSONObject attrs = state.optJSONObject("attributes");
      if (attrs != null) {
        temp = (int) attrs.optDouble("temperature", temp);
        tempView.setText(temp + "\u00b0");
        String fanMode = attrs.optString("fan_mode", "");
        for (int i = 0; i < AC_MODES.length; i++) {
          modeChips[i].setBackground(roundedBg(isOn && AC_MODES[i].equals(hvac) ? CHIP_ACTIVE : CHIP_BG, 24));
        }
        for (int i = 0; i < AC_FAN_MODES.length; i++) {
          fanChips[i].setBackground(roundedBg(isOn && AC_FAN_MODES[i].equals(fanMode) ? CHIP_ACTIVE : CHIP_BG, 24));
        }
      }
    }

    @Override
    public void applyUnknown() {
      modeText.setText("?");
    }

    private String capitalize(String s) {
      if (s == null || s.isEmpty()) return s;
      return Character.toUpperCase(s.charAt(0)) + s.substring(1).replace('_', ' ');
    }
  }

  private interface Card {
    String entityId();
    void applyState(JSONObject state);
    void applyUnknown();
  }

  // ---- lifecycle --------------------------------------------------------------------------

  public void start() {
    if (started) return;
    started = true;
    poll();
    handler.postDelayed(pollTick, POLL_MS);
  }

  public void stop() {
    started = false;
    handler.removeCallbacks(pollTick);
  }

  /** Called by the menu's "Refresh HA cards" action, or after Wi-Fi reconnects. */
  public void refresh() {
    poll();
  }

  private void poll() {
    String baseUrl = haUrl();
    String token = haToken();
    if (token == null || token.isEmpty()) {
      handler.post(() -> status.setText("No Home Assistant token set. See kiosk README."));
      return;
    }
    new Thread(() -> {
      boolean anyFailed = false;
      for (Card c : cards) {
        try {
          String json = httpGet(baseUrl + "/api/states/" + c.entityId(), token);
          JSONObject state = new JSONObject(json);
          handler.post(() -> c.applyState(state));
        } catch (Exception e) {
          Log.w(TAG, "State fetch failed for " + c.entityId() + ": " + e.getMessage());
          anyFailed = true;
          handler.post(c::applyUnknown);
        }
      }
      boolean failed = anyFailed;
      handler.post(() -> status.setText(failed
          ? "Can't reach Home Assistant \u2014 retrying"
          : "Updated just now"));
    }, "ha-poll").start();
  }

  private String haUrl() {
    return prefs.getString(PREF_HA_URL, DEFAULT_HA_URL);
  }

  private String haToken() {
    return prefs.getString(PREF_HA_TOKEN, null);
  }

  /** Fire-and-forget a Home Assistant service call; re-polls shortly after so the UI reflects it. */
  private void callService(String domain, String service, String entityId, JSONObject extraBody) {
    String baseUrl = haUrl();
    String token = haToken();
    if (token == null || token.isEmpty()) return;
    new Thread(() -> {
      try {
        JSONObject body = extraBody != null ? extraBody : new JSONObject();
        body.put("entity_id", entityId);
        httpPost(baseUrl + "/api/services/" + domain + "/" + service, token, body);
      } catch (Exception e) {
        Log.w(TAG, "Service call failed (" + domain + "/" + service + " on " + entityId + "): " + e.getMessage());
      }
      handler.postDelayed(HaCards.this::poll, 600);
    }, "ha-call").start();
  }

  // ---- bare HttpURLConnection helpers (no extra libraries, matches the rest of this app) ----

  private static String httpGet(String url, String token) throws IOException {
    HttpURLConnection c = null;
    try {
      c = (HttpURLConnection) new URL(url).openConnection();
      c.setRequestMethod("GET");
      c.setConnectTimeout(CONNECT_TIMEOUT_MS);
      c.setReadTimeout(READ_TIMEOUT_MS);
      c.setRequestProperty("Authorization", "Bearer " + token);
      c.setRequestProperty("Content-Type", "application/json");
      int code = c.getResponseCode();
      InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
      String body = readAll(in);
      if (code < 200 || code >= 300) throw new IOException("HTTP " + code + ": " + body);
      return body;
    } finally {
      if (c != null) c.disconnect();
    }
  }

  private static void httpPost(String url, String token, JSONObject body) throws IOException {
    HttpURLConnection c = null;
    try {
      c = (HttpURLConnection) new URL(url).openConnection();
      c.setRequestMethod("POST");
      c.setConnectTimeout(CONNECT_TIMEOUT_MS);
      c.setReadTimeout(READ_TIMEOUT_MS);
      c.setDoOutput(true);
      c.setRequestProperty("Authorization", "Bearer " + token);
      c.setRequestProperty("Content-Type", "application/json");
      byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
      try (OutputStream out = c.getOutputStream()) { out.write(payload); }
      int code = c.getResponseCode();
      InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
      String resp = readAll(in);
      if (code < 200 || code >= 300) throw new IOException("HTTP " + code + ": " + resp);
    } finally {
      if (c != null) c.disconnect();
    }
  }

  private static String readAll(InputStream in) throws IOException {
    if (in == null) return "";
    StringBuilder sb = new StringBuilder();
    try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      String line;
      while ((line = r.readLine()) != null) sb.append(line);
    }
    return sb.toString();
  }
}
