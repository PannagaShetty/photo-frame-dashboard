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
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
 * Native Home Assistant control cards, replacing the old WebView dashboard.
 * Talks straight to the HA REST API (no browser, no remote dashboard to host).
 *
 * Set the HA base URL and a long-lived access token once, saved for every later launch:
 *   adb shell am start -n com.wesbos.homehq/.MainActivity --es ha_url http://192.168.0.240 --es ha_token <token>
 *
 * Devices are hardcoded below (ENTITIES) rather than discovered, since this frame only ever
 * controls the same five things. Add a row to ENTITIES to wire up another entity.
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
  // percentage (percentage_step: 1.0) - map simple speed buttons onto percentages ourselves.
  private static final int[] FAN_SPEEDS = {0, 33, 66, 100};
  private static final String[] FAN_SPEED_LABELS = {"Off", "Low", "Med", "High"};
  private static final String[] AC_MODES = {"auto", "cool", "dry", "fan_only", "heat"};
  private static final String[] AC_MODE_LABELS = {"Auto", "Cool", "Dry", "Fan", "Heat"};
  private static final String[] AC_FAN_MODES = {"auto", "low", "medium", "high"};
  private static final String[] AC_FAN_LABELS = {"Auto", "Low", "Med", "High"};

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
    setBackgroundColor(Color.rgb(17, 17, 17));
    build();
  }

  private int dp(float v) {
    return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
  }

  private void build() {
    ScrollView scroll = new ScrollView(getContext());
    LinearLayout column = new LinearLayout(getContext());
    column.setOrientation(LinearLayout.VERTICAL);
    column.setPadding(dp(24), dp(20), dp(24), dp(20));

    status = new TextView(getContext());
    status.setTextColor(Color.rgb(150, 150, 150));
    status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    status.setPadding(0, 0, 0, dp(12));
    column.addView(status);

    addToggleCard(column, "Tube Light", "switch.room_switch_switch_2", "switch");
    addToggleCard(column, "Air Bed", "switch.room_switch_switch_3", "switch");
    addFanCard(column, "Ceiling Fan", "fan.room_fan_room_fan");
    addAcCard(column, "Panasonic AC", "climate.bedroom_panasonic_ac_panasonic_ac");
    addToggleCard(column, "AC Plug", "switch.bedroom_ac_plug", "switch");

    scroll.addView(column, new ScrollView.LayoutParams(
        ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
    addView(scroll, new FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
  }

  // ---- card scaffolding -----------------------------------------------------------------

  private LinearLayout cardShell(LinearLayout parent, String title) {
    LinearLayout card = new LinearLayout(getContext());
    card.setOrientation(LinearLayout.VERTICAL);
    GradientDrawable bg = new GradientDrawable();
    bg.setColor(Color.argb(220, 32, 32, 32));
    bg.setCornerRadius(dp(14));
    bg.setStroke(dp(1), Color.rgb(70, 70, 70));
    card.setBackground(bg);
    card.setPadding(dp(20), dp(16), dp(20), dp(16));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    lp.bottomMargin = dp(16);
    parent.addView(card, lp);

    TextView label = new TextView(getContext());
    label.setText(title);
    label.setTextColor(Color.WHITE);
    label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
    label.setPadding(0, 0, 0, dp(10));
    card.addView(label);
    return card;
  }

  private Button pill(String text) {
    Button b = new Button(getContext());
    b.setText(text);
    b.setAllCaps(false);
    b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
    b.setTextColor(Color.WHITE);
    b.setPadding(dp(18), dp(10), dp(18), dp(10));
    paintPill(b, false);
    return b;
  }

  private void paintPill(Button b, boolean active) {
    GradientDrawable d = new GradientDrawable();
    d.setCornerRadius(dp(10));
    if (active) {
      d.setColor(Color.rgb(46, 125, 50));
      d.setStroke(dp(1), Color.rgb(102, 187, 106));
    } else {
      d.setColor(Color.rgb(55, 55, 55));
      d.setStroke(dp(1), Color.rgb(90, 90, 90));
    }
    b.setBackground(d);
  }

  private LinearLayout row(LinearLayout parent) {
    LinearLayout r = new LinearLayout(getContext());
    r.setOrientation(LinearLayout.HORIZONTAL);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    lp.topMargin = dp(6);
    parent.addView(r, lp);
    return r;
  }

  private LinearLayout.LayoutParams gap() {
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    lp.rightMargin = dp(10);
    return lp;
  }

  // ---- simple on/off switches -----------------------------------------------------------

  private void addToggleCard(LinearLayout parent, String title, String entityId, String domain) {
    LinearLayout card = cardShell(parent, title);
    Button toggle = pill("...");
    LinearLayout r = row(card);
    r.addView(toggle, gap());
    ToggleCard c = new ToggleCard(entityId, domain, toggle);
    toggle.setOnClickListener(v -> callService(domain, c.isOn ? "turn_off" : "turn_on", entityId, null));
    cards.add(c);
  }

  private class ToggleCard implements Card {
    final String entityId, domain;
    final Button toggle;
    boolean isOn;

    ToggleCard(String entityId, String domain, Button toggle) {
      this.entityId = entityId;
      this.domain = domain;
      this.toggle = toggle;
    }

    @Override
    public String entityId() { return entityId; }

    @Override
    public void applyState(JSONObject state) {
      isOn = "on".equals(state.optString("state"));
      toggle.setText(isOn ? "On" : "Off");
      paintPill(toggle, isOn);
    }

    @Override
    public void applyUnknown() {
      toggle.setText("?");
      paintPill(toggle, false);
    }
  }

  // ---- ceiling fan: power + speed buttons ------------------------------------------------

  private void addFanCard(LinearLayout parent, String title, String entityId) {
    LinearLayout card = cardShell(parent, title);
    Button power = pill("...");
    LinearLayout powerRow = row(card);
    powerRow.addView(power, gap());

    Button[] speedButtons = new Button[FAN_SPEEDS.length];
    LinearLayout speedRow = row(card);
    for (int i = 0; i < FAN_SPEEDS.length; i++) {
      speedButtons[i] = pill(FAN_SPEED_LABELS[i]);
      speedRow.addView(speedButtons[i], gap());
    }

    FanCard c = new FanCard(entityId, power, speedButtons);
    power.setOnClickListener(v -> callService("fan", c.isOn ? "turn_off" : "turn_on", entityId, null));
    for (int i = 0; i < FAN_SPEEDS.length; i++) {
      int percentage = FAN_SPEEDS[i];
      speedButtons[i].setOnClickListener(v -> {
        if (percentage == 0) {
          callService("fan", "turn_off", entityId, null);
        } else {
          JSONObject body = new JSONObject();
          try { body.put("percentage", percentage); } catch (JSONException ignored) { }
          callService("fan", "set_percentage", entityId, body);
        }
      });
    }
    cards.add(c);
  }

  private class FanCard implements Card {
    final String entityId;
    final Button power;
    final Button[] speedButtons;
    boolean isOn;

    FanCard(String entityId, Button power, Button[] speedButtons) {
      this.entityId = entityId;
      this.power = power;
      this.speedButtons = speedButtons;
    }

    @Override
    public String entityId() { return entityId; }

    @Override
    public void applyState(JSONObject state) {
      isOn = "on".equals(state.optString("state"));
      power.setText(isOn ? "On" : "Off");
      paintPill(power, isOn);
      int pct = state.optJSONObject("attributes") != null
          ? state.optJSONObject("attributes").optInt("percentage", -1) : -1;
      for (int i = 0; i < FAN_SPEEDS.length; i++) {
        boolean active = isOn && pct >= 0 && closest(pct) == i;
        paintPill(speedButtons[i], active);
      }
    }

    private int closest(int pct) {
      int best = 0, bestDiff = Integer.MAX_VALUE;
      for (int i = 0; i < FAN_SPEEDS.length; i++) {
        int diff = Math.abs(FAN_SPEEDS[i] - pct);
        if (diff < bestDiff) { bestDiff = diff; best = i; }
      }
      return best;
    }

    @Override
    public void applyUnknown() {
      power.setText("?");
      paintPill(power, false);
      for (Button b : speedButtons) paintPill(b, false);
    }
  }

  // ---- Panasonic AC: power + mode + temperature + fan speed ------------------------------

  private void addAcCard(LinearLayout parent, String title, String entityId) {
    LinearLayout card = cardShell(parent, title);

    Button power = pill("...");
    TextView temp = new TextView(getContext());
    temp.setTextColor(Color.WHITE);
    temp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
    temp.setGravity(Gravity.CENTER);
    temp.setMinWidth(dp(64));
    Button minus = pill("-");
    Button plus = pill("+");
    LinearLayout topRow = row(card);
    topRow.addView(power, gap());
    topRow.addView(minus, gap());
    topRow.addView(temp, gap());
    topRow.addView(plus, gap());

    Button[] modeButtons = new Button[AC_MODES.length];
    LinearLayout modeRow = row(card);
    for (int i = 0; i < AC_MODES.length; i++) {
      modeButtons[i] = pill(AC_MODE_LABELS[i]);
      modeRow.addView(modeButtons[i], gap());
    }

    Button[] fanButtons = new Button[AC_FAN_MODES.length];
    LinearLayout fanRow = row(card);
    for (int i = 0; i < AC_FAN_MODES.length; i++) {
      fanButtons[i] = pill(AC_FAN_LABELS[i]);
      fanRow.addView(fanButtons[i], gap());
    }

    AcCard c = new AcCard(entityId, power, temp, modeButtons, fanButtons);
    power.setOnClickListener(v -> {
      if (c.isOn) {
        setHvacMode(entityId, "off");
      } else {
        setHvacMode(entityId, c.lastMode != null ? c.lastMode : "cool");
      }
    });
    minus.setOnClickListener(v -> c.nudgeTemp(-1));
    plus.setOnClickListener(v -> c.nudgeTemp(1));
    for (int i = 0; i < AC_MODES.length; i++) {
      String mode = AC_MODES[i];
      modeButtons[i].setOnClickListener(v -> setHvacMode(entityId, mode));
    }
    for (int i = 0; i < AC_FAN_MODES.length; i++) {
      String fanMode = AC_FAN_MODES[i];
      fanButtons[i].setOnClickListener(v -> {
        JSONObject body = new JSONObject();
        try { body.put("fan_mode", fanMode); } catch (JSONException ignored) { }
        callService("climate", "set_fan_mode", entityId, body);
      });
    }
    cards.add(c);
  }

  private void setHvacMode(String entityId, String mode) {
    JSONObject body = new JSONObject();
    try { body.put("hvac_mode", mode); } catch (JSONException ignored) { }
    callService("climate", "set_hvac_mode", entityId, body);
  }

  private class AcCard implements Card {
    final String entityId;
    final Button power;
    final TextView tempView;
    final Button[] modeButtons;
    final Button[] fanButtons;
    boolean isOn;
    String lastMode;
    int temp = 24;

    AcCard(String entityId, Button power, TextView tempView, Button[] modeButtons, Button[] fanButtons) {
      this.entityId = entityId;
      this.power = power;
      this.tempView = tempView;
      this.modeButtons = modeButtons;
      this.fanButtons = fanButtons;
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
      power.setText(isOn ? "On" : "Off");
      paintPill(power, isOn);
      JSONObject attrs = state.optJSONObject("attributes");
      if (attrs != null) {
        temp = (int) attrs.optDouble("temperature", temp);
        tempView.setText(temp + "\u00b0");
        String fanMode = attrs.optString("fan_mode", "");
        for (int i = 0; i < AC_MODES.length; i++) paintPill(modeButtons[i], isOn && AC_MODES[i].equals(hvac));
        for (int i = 0; i < AC_FAN_MODES.length; i++) paintPill(fanButtons[i], isOn && AC_FAN_MODES[i].equals(fanMode));
      }
    }

    @Override
    public void applyUnknown() {
      power.setText("?");
      paintPill(power, false);
      for (Button b : modeButtons) paintPill(b, false);
      for (Button b : fanButtons) paintPill(b, false);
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
