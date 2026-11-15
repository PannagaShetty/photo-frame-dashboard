package com.wesbos.homehq;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * A small QR code encoder (ISO/IEC 18004) for short text such as the photo page URL: byte mode,
 * error correction level M, versions 1 to 9 (up to 180 bytes), best of the eight masks. Pure Java
 * so it needs no library (the kiosk builds without Gradle). The steps follow Project Nayuki's QR Code
 * generator (MIT licence).
 */
final class QrCode {
  // Level M, indexed by version (index 0 unused).
  private static final int[] ECC_PER_BLOCK = {-1, 10, 16, 26, 18, 24, 16, 18, 22, 22};
  private static final int[] NUM_BLOCKS = {-1, 1, 1, 1, 2, 2, 4, 4, 4, 5};
  private static final int MAX_VERSION = 9;
  private static final int ECL_M_BITS = 0; // format bits for level M

  final int size;
  private final boolean[][] modules; // [y][x], true = dark
  private final boolean[][] isFunction;

  private QrCode(int version) {
    size = version * 4 + 17;
    modules = new boolean[size][size];
    isFunction = new boolean[size][size];
  }

  boolean dark(int x, int y) {
    return modules[y][x];
  }

  /** Encodes text, or returns null when it is too long for version 9. */
  static QrCode encode(String text) {
    byte[] data = text.getBytes(StandardCharsets.UTF_8);
    int version = 1;
    for (; version <= MAX_VERSION; version++) {
      if (4 + 8 + data.length * 8 <= dataCodewords(version) * 8) break;
    }
    if (version > MAX_VERSION) return null;

    // Mode indicator, 8-bit count (versions 1-9), data, terminator, pad bytes.
    int capacityBits = dataCodewords(version) * 8;
    BitBuffer bb = new BitBuffer();
    bb.append(0x4, 4);
    bb.append(data.length, 8);
    for (byte b : data) bb.append(b & 0xFF, 8);
    bb.append(0, Math.min(4, capacityBits - bb.length));
    bb.append(0, (8 - bb.length % 8) % 8);
    for (int pad = 0xEC; bb.length < capacityBits; pad ^= 0xEC ^ 0x11) bb.append(pad, 8);
    byte[] codewords = addEccAndInterleave(bb.toBytes(), version);

    QrCode qr = new QrCode(version);
    qr.drawFunctionPatterns(version);
    qr.drawCodewords(codewords);
    int bestMask = 0;
    long bestPenalty = Long.MAX_VALUE;
    for (int mask = 0; mask < 8; mask++) {
      qr.applyMask(mask);
      qr.drawFormatBits(mask);
      long p = qr.penalty();
      if (p < bestPenalty) {
        bestPenalty = p;
        bestMask = mask;
      }
      qr.applyMask(mask); // XOR again to undo
    }
    qr.applyMask(bestMask);
    qr.drawFormatBits(bestMask);
    return qr;
  }

  // ---- Layout ----

  private void drawFunctionPatterns(int version) {
    for (int i = 0; i < size; i++) {
      setFunction(6, i, i % 2 == 0);
      setFunction(i, 6, i % 2 == 0);
    }
    drawFinder(3, 3);
    drawFinder(size - 4, 3);
    drawFinder(3, size - 4);
    int[] align = alignmentPositions(version);
    int n = align.length;
    for (int i = 0; i < n; i++) {
      for (int j = 0; j < n; j++) {
        if ((i == 0 && j == 0) || (i == 0 && j == n - 1) || (i == n - 1 && j == 0)) continue;
        drawAlignment(align[i], align[j]);
      }
    }
    drawFormatBits(0); // reserve the area; redrawn with the real mask later
    if (version >= 7) {
      int rem = version;
      for (int i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
      int bits = version << 12 | rem;
      for (int i = 0; i < 18; i++) {
        boolean bit = ((bits >>> i) & 1) != 0;
        int a = size - 11 + i % 3;
        int b = i / 3;
        setFunction(a, b, bit);
        setFunction(b, a, bit);
      }
    }
  }

  private void drawFormatBits(int mask) {
    int data = ECL_M_BITS << 3 | mask;
    int rem = data;
    for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
    int bits = (data << 10 | rem) ^ 0x5412;
    for (int i = 0; i <= 5; i++) setFunction(8, i, bit(bits, i));
    setFunction(8, 7, bit(bits, 6));
    setFunction(8, 8, bit(bits, 7));
    setFunction(7, 8, bit(bits, 8));
    for (int i = 9; i < 15; i++) setFunction(14 - i, 8, bit(bits, i));
    for (int i = 0; i < 8; i++) setFunction(size - 1 - i, 8, bit(bits, i));
    for (int i = 8; i < 15; i++) setFunction(8, size - 15 + i, bit(bits, i));
    setFunction(8, size - 8, true); // the dark module
  }

  private void drawFinder(int cx, int cy) {
    for (int dy = -4; dy <= 4; dy++) {
      for (int dx = -4; dx <= 4; dx++) {
        int d = Math.max(Math.abs(dx), Math.abs(dy));
        int x = cx + dx, y = cy + dy;
        if (x >= 0 && x < size && y >= 0 && y < size) setFunction(x, y, d != 2 && d != 4);
      }
    }
  }

  private void drawAlignment(int cx, int cy) {
    for (int dy = -2; dy <= 2; dy++) {
      for (int dx = -2; dx <= 2; dx++) {
        setFunction(cx + dx, cy + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
      }
    }
  }

  private void setFunction(int x, int y, boolean dark) {
    modules[y][x] = dark;
    isFunction[y][x] = true;
  }

  private void drawCodewords(byte[] data) {
    int i = 0;
    for (int right = size - 1; right >= 1; right -= 2) {
      if (right == 6) right = 5;
      for (int vert = 0; vert < size; vert++) {
        for (int j = 0; j < 2; j++) {
          int x = right - j;
          boolean upward = ((right + 1) & 2) == 0;
          int y = upward ? size - 1 - vert : vert;
          if (!isFunction[y][x] && i < data.length * 8) {
            modules[y][x] = bit(data[i >>> 3], 7 - (i & 7));
            i++;
          }
        }
      }
    }
  }

  private void applyMask(int mask) {
    for (int y = 0; y < size; y++) {
      for (int x = 0; x < size; x++) {
        boolean invert;
        switch (mask) {
          case 0: invert = (x + y) % 2 == 0; break;
          case 1: invert = y % 2 == 0; break;
          case 2: invert = x % 3 == 0; break;
          case 3: invert = (x + y) % 3 == 0; break;
          case 4: invert = (x / 3 + y / 2) % 2 == 0; break;
          case 5: invert = x * y % 2 + x * y % 3 == 0; break;
          case 6: invert = (x * y % 2 + x * y % 3) % 2 == 0; break;
          default: invert = ((x + y) % 2 + x * y % 3) % 2 == 0; break;
        }
        if (invert && !isFunction[y][x]) modules[y][x] = !modules[y][x];
      }
    }
  }

  /** The standard's penalty score (runs, 2x2 blocks, finder-like patterns, dark balance). */
  private long penalty() {
    long result = 0;
    for (int pass = 0; pass < 2; pass++) { // rows, then columns
      for (int a = 0; a < size; a++) {
        int run = 0;
        boolean prev = false;
        for (int b = 0; b < size; b++) {
          boolean c = pass == 0 ? modules[a][b] : modules[b][a];
          if (b > 0 && c == prev) {
            run++;
            if (run == 5) result += 3;
            else if (run > 5) result++;
          } else {
            run = 1;
            prev = c;
          }
        }
        // 1:1:3:1:1 with four light modules on one side (or the edge).
        for (int b = 0; b + 6 < size; b++) {
          if (at(pass, a, b) && !at(pass, a, b + 1) && at(pass, a, b + 2) && at(pass, a, b + 3)
              && at(pass, a, b + 4) && !at(pass, a, b + 5) && at(pass, a, b + 6)) {
            if (lightRun(pass, a, b - 4, b) || lightRun(pass, a, b + 7, b + 11)) result += 40;
          }
        }
      }
    }
    for (int y = 0; y + 1 < size; y++) {
      for (int x = 0; x + 1 < size; x++) {
        boolean c = modules[y][x];
        if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) result += 3;
      }
    }
    int dark = 0;
    for (boolean[] row : modules) for (boolean c : row) if (c) dark++;
    int total = size * size;
    int k = (Math.abs(dark * 20 - total * 10) + total - 1) / total - 1;
    result += Math.max(0, k) * 10L;
    return result;
  }

  private boolean at(int pass, int a, int b) {
    return pass == 0 ? modules[a][b] : modules[b][a];
  }

  /** True when every module in [from, to) on the line is light; outside the symbol counts as light. */
  private boolean lightRun(int pass, int a, int from, int to) {
    for (int b = from; b < to; b++) if (b >= 0 && b < size && at(pass, a, b)) return false;
    return true;
  }

  // ---- Capacity and error correction ----

  private static int rawModules(int version) {
    int result = (16 * version + 128) * version + 64;
    if (version >= 2) {
      int numAlign = version / 7 + 2;
      result -= (25 * numAlign - 10) * numAlign - 55;
      if (version >= 7) result -= 36;
    }
    return result;
  }

  private static int dataCodewords(int version) {
    return rawModules(version) / 8 - ECC_PER_BLOCK[version] * NUM_BLOCKS[version];
  }

  private static int[] alignmentPositions(int version) {
    if (version == 1) return new int[0];
    int numAlign = version / 7 + 2;
    int step = (version * 4 + numAlign * 2 + 1) / (numAlign * 2 - 2) * 2;
    int[] result = new int[numAlign];
    result[0] = 6;
    for (int i = numAlign - 1, pos = version * 4 + 10; i >= 1; i--, pos -= step) result[i] = pos;
    return result;
  }

  private static byte[] addEccAndInterleave(byte[] data, int version) {
    int numBlocks = NUM_BLOCKS[version];
    int ecc = ECC_PER_BLOCK[version];
    int raw = rawModules(version) / 8;
    int numShort = numBlocks - raw % numBlocks;
    int shortLen = raw / numBlocks; // data + ecc of a short block
    byte[] divisor = rsDivisor(ecc);
    byte[][] dataBlocks = new byte[numBlocks][];
    byte[][] eccBlocks = new byte[numBlocks][];
    for (int i = 0, k = 0; i < numBlocks; i++) {
      int len = shortLen - ecc + (i < numShort ? 0 : 1);
      dataBlocks[i] = new byte[len];
      System.arraycopy(data, k, dataBlocks[i], 0, len);
      k += len;
      eccBlocks[i] = rsRemainder(dataBlocks[i], divisor);
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream(raw);
    for (int i = 0; i <= shortLen - ecc; i++) {
      for (byte[] block : dataBlocks) if (i < block.length) out.write(block[i]);
    }
    for (int i = 0; i < ecc; i++) for (byte[] block : eccBlocks) out.write(block[i]);
    return out.toByteArray();
  }

  private static byte[] rsDivisor(int degree) {
    byte[] result = new byte[degree];
    result[degree - 1] = 1;
    int root = 1;
    for (int i = 0; i < degree; i++) {
      for (int j = 0; j < degree; j++) {
        result[j] = (byte) gfMul(result[j] & 0xFF, root);
        if (j + 1 < degree) result[j] ^= result[j + 1];
      }
      root = gfMul(root, 0x02);
    }
    return result;
  }

  private static byte[] rsRemainder(byte[] data, byte[] divisor) {
    byte[] result = new byte[divisor.length];
    for (byte b : data) {
      int factor = (b ^ result[0]) & 0xFF;
      System.arraycopy(result, 1, result, 0, result.length - 1);
      result[result.length - 1] = 0;
      for (int i = 0; i < result.length; i++) result[i] ^= (byte) gfMul(divisor[i] & 0xFF, factor);
    }
    return result;
  }

  private static int gfMul(int x, int y) {
    int z = 0;
    for (int i = 7; i >= 0; i--) {
      z = (z << 1) ^ ((z >>> 7) * 0x11D);
      z ^= ((y >>> i) & 1) * x;
    }
    return z;
  }

  private static boolean bit(int x, int i) {
    return ((x >>> i) & 1) != 0;
  }

  private static final class BitBuffer {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private int current;
    int length;

    void append(int value, int bits) {
      for (int i = bits - 1; i >= 0; i--) {
        current = current << 1 | ((value >>> i) & 1);
        length++;
        if (length % 8 == 0) {
          bytes.write(current);
          current = 0;
        }
      }
    }

    byte[] toBytes() {
      return bytes.toByteArray(); // callers pad to a whole byte first
    }
  }
}
