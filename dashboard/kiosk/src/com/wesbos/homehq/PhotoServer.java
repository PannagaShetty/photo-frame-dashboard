package com.wesbos.homehq;

import android.graphics.BitmapFactory;
import android.util.Base64;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * The photo page on the local network, at http://<frame-ip>:8080/, for adding and removing the
 * slideshow's photos from a browser. No external server is involved. Every request needs HTTP Basic
 * auth with the PIN as the password (any user name). Set the PIN once, and the server starts:
 *   adb shell am start -n com.wesbos.homehq/.MainActivity --es photo_pin <pin>
 * With no PIN the server stays off. Routes:
 *   GET /                 the page (res/raw/photos.html)
 *   GET /api/photos       JSON list and free space
 *   GET /photos/<name>    one photo
 *   PUT /photos/<name>    add or replace one (raw JPEG, PNG or WebP body)
 *   DELETE /photos/<name> remove one
 */
final class PhotoServer {
  static final int PORT = 8080;
  static final long MAX_UPLOAD = 40L * 1024 * 1024;
  static final long KEEP_FREE = 200L * 1024 * 1024;
  static final int MAX_HEADERS = 16 * 1024;
  static final int TIMEOUT_MS = 30000;
  static final long FAIL_DELAY_MS = 1500;
  private static final Pattern NAME = Pattern.compile(
      "[A-Za-z0-9][A-Za-z0-9._-]{0,120}\\.(jpe?g|png|webp)", Pattern.CASE_INSENSITIVE);

  private final File dir;
  private final byte[] pin;
  private final byte[] page;
  private final Runnable onChange;
  private final ExecutorService pool = Executors.newFixedThreadPool(4);
  private volatile ServerSocket socket;

  PhotoServer(File dir, String pin, byte[] page, Runnable onChange) {
    this.dir = dir;
    this.pin = pin.getBytes(StandardCharsets.UTF_8);
    this.page = page;
    this.onChange = onChange;
  }

  static boolean isPhotoName(String name) {
    return NAME.matcher(name).matches();
  }

  void start() {
    new Thread(() -> {
      try {
        ServerSocket s = new ServerSocket(PORT);
        socket = s;
        Log.i(MainActivity.TAG, "Photo page listening on port " + PORT);
        while (!s.isClosed()) {
          Socket c = s.accept();
          pool.execute(() -> handle(c));
        }
      } catch (IOException e) {
        if (socket == null || !socket.isClosed()) Log.w(MainActivity.TAG, "Photo page stopped", e);
      }
    }, "photo-server").start();
  }

  void stop() {
    ServerSocket s = socket;
    if (s == null) {
      // Not bound yet: close it as soon as it is.
      new Thread(() -> {
        try {
          Thread.sleep(2000);
        } catch (InterruptedException ignored) {
          // fall through
        }
        stop();
      }).start();
      return;
    }
    try {
      s.close();
    } catch (IOException ignored) {
      // already closed
    }
    pool.shutdownNow();
  }

  private void handle(Socket c) {
    try {
      c.setSoTimeout(TIMEOUT_MS);
      InputStream in = new BufferedInputStream(c.getInputStream());
      OutputStream out = c.getOutputStream();
      String head = readHead(in);
      if (head == null) {
        send(out, 400, "text/plain", "Bad request".getBytes(StandardCharsets.UTF_8), null);
        return;
      }
      String[] lines = head.split("\r\n");
      String[] req = lines[0].split(" ");
      if (req.length < 2) {
        send(out, 400, "text/plain", "Bad request".getBytes(StandardCharsets.UTF_8), null);
        return;
      }
      Map<String, String> headers = new HashMap<>();
      for (int i = 1; i < lines.length; i++) {
        int colon = lines[i].indexOf(':');
        if (colon > 0) {
          headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim());
        }
      }
      if (!authorized(headers.get("authorization"))) {
        Thread.sleep(FAIL_DELAY_MS); // slows down PIN guessing
        Map<String, String> extra = new HashMap<>();
        extra.put("WWW-Authenticate", "Basic realm=\"Photo frame\", charset=\"UTF-8\"");
        send(out, 401, "text/plain", "Enter the frame's PIN as the password.".getBytes(StandardCharsets.UTF_8), extra);
        return;
      }
      route(req[0], req[1], headers, in, out);
    } catch (Exception e) {
      Log.w(MainActivity.TAG, "Photo page request failed: " + e);
    } finally {
      try {
        c.close();
      } catch (IOException ignored) {
        // already closed
      }
    }
  }

  private void route(String method, String target, Map<String, String> headers, InputStream in, OutputStream out)
      throws IOException {
    String path = target;
    int q = path.indexOf('?');
    if (q >= 0) path = path.substring(0, q);
    if (method.equals("GET") && path.equals("/")) {
      send(out, 200, "text/html; charset=utf-8", page, null);
      return;
    }
    if (method.equals("GET") && path.equals("/api/photos")) {
      send(out, 200, "application/json", listJson().getBytes(StandardCharsets.UTF_8), null);
      return;
    }
    if (!path.startsWith("/photos/")) {
      send(out, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8), null);
      return;
    }
    String name = URLDecoder.decode(path.substring("/photos/".length()), "UTF-8");
    if (!isPhotoName(name)) {
      send(out, 400, "text/plain", "Bad photo name".getBytes(StandardCharsets.UTF_8), null);
      return;
    }
    File f = new File(dir, name);
    switch (method) {
      case "GET":
        sendFile(out, f);
        return;
      case "PUT":
        receive(out, f, headers, in);
        return;
      case "DELETE":
        if (f.delete()) {
          Log.i(MainActivity.TAG, "Photo removed: " + name);
          onChange.run();
          send(out, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), null);
        } else {
          send(out, 404, "text/plain", "No such photo".getBytes(StandardCharsets.UTF_8), null);
        }
        return;
      default:
        send(out, 405, "text/plain", "Method not allowed".getBytes(StandardCharsets.UTF_8), null);
    }
  }

  /** Writes to a temporary file, keeps it only if Android can decode it, then moves it in place. */
  private void receive(OutputStream out, File f, Map<String, String> headers, InputStream in) throws IOException {
    long length;
    try {
      length = Long.parseLong(headers.get("content-length"));
    } catch (NumberFormatException | NullPointerException e) {
      send(out, 411, "text/plain", "Length required".getBytes(StandardCharsets.UTF_8), null);
      return;
    }
    if (length <= 0 || length > MAX_UPLOAD) {
      send(out, 413, "text/plain", "Photo too large (40 MB at most)".getBytes(StandardCharsets.UTF_8), null);
      return;
    }
    if (dir.getUsableSpace() < length + KEEP_FREE) {
      send(out, 507, "text/plain", "The frame is out of space".getBytes(StandardCharsets.UTF_8), null);
      return;
    }
    if ("100-continue".equalsIgnoreCase(headers.get("expect"))) {
      out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
    }
    File tmp = new File(dir, ".upload-" + Thread.currentThread().getId() + "-" + System.nanoTime());
    try {
      try (FileOutputStream w = new FileOutputStream(tmp)) {
        byte[] buf = new byte[64 * 1024];
        long left = length;
        while (left > 0) {
          int n = in.read(buf, 0, (int) Math.min(buf.length, left));
          if (n < 0) throw new IOException("Upload ended early");
          w.write(buf, 0, n);
          left -= n;
        }
        w.getFD().sync();
      }
      BitmapFactory.Options o = new BitmapFactory.Options();
      o.inJustDecodeBounds = true;
      BitmapFactory.decodeFile(tmp.getPath(), o);
      if (o.outWidth <= 0 || o.outHeight <= 0) {
        send(out, 415, "text/plain", "Not a JPEG, PNG or WebP image".getBytes(StandardCharsets.UTF_8), null);
        return;
      }
      if (!tmp.renameTo(f)) throw new IOException("Could not save " + f.getName());
      Log.i(MainActivity.TAG, "Photo saved: " + f.getName() + " (" + o.outWidth + "x" + o.outHeight + ")");
      onChange.run();
      send(out, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), null);
    } finally {
      if (tmp.exists() && !tmp.delete()) Log.w(MainActivity.TAG, "Could not remove " + tmp.getName());
    }
  }

  private String listJson() {
    List<File> photos = Slideshow.listPhotos(dir);
    Collections.sort(photos, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
    StringBuilder j = new StringBuilder("{\"free\":").append(dir.getUsableSpace()).append(",\"photos\":[");
    for (int i = 0; i < photos.size(); i++) {
      File f = photos.get(i);
      if (i > 0) j.append(',');
      // Names match NAME, so they need no escaping.
      j.append("{\"name\":\"").append(f.getName()).append("\",\"size\":").append(f.length())
          .append(",\"modified\":").append(f.lastModified()).append('}');
    }
    return j.append("]}").toString();
  }

  private boolean authorized(String header) {
    if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) return false;
    try {
      String decoded = new String(Base64.decode(header.substring(6).trim(), Base64.DEFAULT), StandardCharsets.UTF_8);
      int colon = decoded.indexOf(':');
      if (colon < 0) return false;
      return MessageDigest.isEqual(pin, decoded.substring(colon + 1).getBytes(StandardCharsets.UTF_8));
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** Reads up to the blank line after the headers; null if it is missing or too long. */
  private static String readHead(InputStream in) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    int last4 = 0;
    while (b.size() < MAX_HEADERS) {
      int ch = in.read();
      if (ch < 0) return null;
      b.write(ch);
      last4 = (last4 << 8) | ch;
      if (last4 == 0x0d0a0d0a) {
        String s = b.toString("ISO-8859-1");
        return s.substring(0, s.length() - 4);
      }
    }
    return null;
  }

  private static void sendFile(OutputStream out, File f) throws IOException {
    if (!f.isFile()) {
      send(out, 404, "text/plain", "No such photo".getBytes(StandardCharsets.UTF_8), null);
      return;
    }
    out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + MainActivity.mimeFor(f.getName())
        + "\r\nContent-Length: " + f.length()
        + "\r\nCache-Control: private, max-age=3600\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
    try (FileInputStream r = new FileInputStream(f)) {
      byte[] buf = new byte[64 * 1024];
      int n;
      while ((n = r.read(buf)) > 0) out.write(buf, 0, n);
    }
    out.flush();
  }

  private static void send(OutputStream out, int code, String type, byte[] body, Map<String, String> extra)
      throws IOException {
    StringBuilder h = new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n")
        .append("Content-Type: ").append(type).append("\r\n")
        .append("Content-Length: ").append(body.length).append("\r\n")
        .append("Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n");
    if (extra != null) {
      for (Map.Entry<String, String> e : extra.entrySet()) h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
    }
    out.write(h.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
    out.write(body);
    out.flush();
  }

  private static String reason(int code) {
    switch (code) {
      case 200: return "OK";
      case 400: return "Bad Request";
      case 401: return "Unauthorized";
      case 404: return "Not Found";
      case 405: return "Method Not Allowed";
      case 411: return "Length Required";
      case 413: return "Payload Too Large";
      case 415: return "Unsupported Media Type";
      case 507: return "Insufficient Storage";
      default: return "Error";
    }
  }
}
