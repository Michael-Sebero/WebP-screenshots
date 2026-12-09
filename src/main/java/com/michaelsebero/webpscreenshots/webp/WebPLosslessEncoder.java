package com.michaelsebero.webpscreenshots.webp;

import java.util.Arrays;

/**
 * A self-contained, pure-Java encoder for lossless WebP (the VP8L bitstream).
 *
 * <p>No native libraries are needed, so it works on every platform Minecraft runs on.
 * The encoder applies the subtract-green, predictor and cross-color transforms, then
 * entropy-codes the residuals with LZ77 backward references, a color cache and
 * spatially-varying canonical Huffman codes, as described in the WebP Lossless
 * Bitstream Specification (RFC 9649).
 */
public final class WebPLosslessEncoder {

    /** Largest width or height a VP8L image can have. */
    public static final int MAX_DIMENSION = 16384;

    private static final int NUM_LITERAL_CODES = 256;
    private static final int NUM_LENGTH_CODES = 24;
    private static final int NUM_DISTANCE_CODES = 40;
    private static final int MAX_COPY_LENGTH = 4096;
    private static final int WINDOW_SIZE = (1 << 20) - 120;
    private static final int MAX_CACHE_BITS = 10;
    private static final int MAX_HUFFMAN_BITS = 15;
    private static final int MAX_CODE_LENGTH_BITS = 7;

    private static final int PREDICTOR_TRANSFORM = 0;
    private static final int CROSS_COLOR_TRANSFORM = 1;
    private static final int SUBTRACT_GREEN_TRANSFORM = 2;

    private static final int[] CODE_LENGTH_ORDER = {
            17, 18, 0, 1, 2, 3, 4, 5, 16, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15
    };

    /** The 120 short-distance codes from the spec, as (x, y) pairs. */
    private static final int[] DISTANCE_MAP = {
            0, 1, 1, 0, 1, 1, -1, 1, 0, 2, 2, 0, 1, 2, -1, 2,
            2, 1, -2, 1, 2, 2, -2, 2, 0, 3, 3, 0, 1, 3, -1, 3,
            3, 1, -3, 1, 2, 3, -2, 3, 3, 2, -3, 2, 0, 4, 4, 0,
            1, 4, -1, 4, 4, 1, -4, 1, 3, 3, -3, 3, 2, 4, -2, 4,
            4, 2, -4, 2, 0, 5, 3, 4, -3, 4, 4, 3, -4, 3, 5, 0,
            1, 5, -1, 5, 5, 1, -5, 1, 2, 5, -2, 5, 5, 2, -5, 2,
            4, 4, -4, 4, 3, 5, -3, 5, 5, 3, -5, 3, 0, 6, 6, 0,
            1, 6, -1, 6, 6, 1, -6, 1, 2, 6, -2, 6, 6, 2, -6, 2,
            4, 5, -4, 5, 5, 4, -5, 4, 3, 6, -3, 6, 6, 3, -6, 3,
            0, 7, 7, 0, 1, 7, -1, 7, 5, 5, -5, 5, 7, 1, -7, 1,
            4, 6, -4, 6, 6, 4, -6, 4, 2, 7, -2, 7, 7, 2, -7, 2,
            3, 7, -3, 7, 7, 3, -7, 3, 5, 6, -5, 6, 6, 5, -6, 5,
            8, 0, 4, 7, -4, 7, 7, 4, -7, 4, 8, 1, 8, 2, 6, 6,
            -6, 6, 8, 3, 5, 7, -5, 7, 7, 5, -7, 5, 8, 4, 6, 7,
            -6, 7, 7, 6, -7, 6, 8, 5, 7, 7, -7, 7, 8, 6, 8, 7
    };

    private WebPLosslessEncoder() {
    }

    /**
     * Encodes an image as a lossless WebP file.
     *
     * @param pixels row-major pixels in 0xAARRGGBB order; not modified
     * @param width  image width, 1..16384
     * @param height image height, 1..16384
     * @return the complete .webp file contents
     */
    public static byte[] encode(int[] pixels, int width, int height) {
        if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
            throw new IllegalArgumentException("WebP images must be 1-" + MAX_DIMENSION
                    + " pixels on each side, got " + width + "x" + height);
        }
        int n = width * height;
        if (pixels.length < n) {
            throw new IllegalArgumentException("Pixel array is smaller than " + width + "x" + height);
        }
        int[] argb = Arrays.copyOf(pixels, n);
        boolean hasAlpha = false;
        for (int p : argb) {
            if ((p >>> 24) != 0xff) {
                hasAlpha = true;
                break;
            }
        }

        BitWriter bw = new BitWriter(Math.max(1024, n));
        bw.put(0x2f, 8);
        bw.put(width - 1, 14);
        bw.put(height - 1, 14);
        bw.put(hasAlpha ? 1 : 0, 1);
        bw.put(0, 3);

        // Transforms are listed in the order they are applied; the decoder undoes them in reverse.
        subtractGreen(argb);
        bw.put(1, 1);
        bw.put(SUBTRACT_GREEN_TRANSFORM, 2);

        int predBits = transformBits(width, height, 4);
        int[] residuals = new int[n];
        int[] modes = applyPredictor(argb, width, height, predBits, residuals);
        bw.put(1, 1);
        bw.put(PREDICTOR_TRANSFORM, 2);
        bw.put(predBits - 2, 3);
        writeSubImage(bw, modes);

        int colorBits = transformBits(width, height, 5);
        int[] multipliers = applyCrossColor(residuals, width, height, colorBits);
        bw.put(1, 1);
        bw.put(CROSS_COLOR_TRANSFORM, 2);
        bw.put(colorBits - 2, 3);
        writeSubImage(bw, multipliers);

        bw.put(0, 1);
        writeMainImage(bw, residuals, width, height);

        return wrapRiff(bw.toByteArray());
    }

    /** Tile size exponent for a transform, shrunk for tiny images so the sub-image stays small. */
    private static int transformBits(int width, int height, int preferred) {
        int bits = preferred;
        while (bits > 2 && tiles(width, bits) * tiles(height, bits) < 4) {
            bits--;
        }
        return bits;
    }

    private static int tiles(int size, int bits) {
        return (size + (1 << bits) - 1) >> bits;
    }

    // ------------------------------------------------------------------ transforms

    private static void subtractGreen(int[] argb) {
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i];
            int g = (p >>> 8) & 0xff;
            int rb = ((p & 0x00ff00ff) + 0x01000100 - ((g << 16) | g)) & 0x00ff00ff;
            argb[i] = (p & 0xff00ff00) | rb;
        }
    }

    /** Per-channel (a - b) mod 256. */
    private static int subPixels(int a, int b) {
        int ag = 0x00ff00ff + (a & 0xff00ff00) - (b & 0xff00ff00);
        int rb = 0xff00ff00 + (a & 0x00ff00ff) - (b & 0x00ff00ff);
        return (ag & 0xff00ff00) | (rb & 0x00ff00ff);
    }

    private static int average2(int a, int b) {
        return (((a ^ b) & 0xfefefefe) >>> 1) + (a & b);
    }

    private static int clip255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    private static int select(int t, int l, int tl) {
        int pl = Math.abs((t >>> 24) - (tl >>> 24))
                + Math.abs(((t >>> 16) & 0xff) - ((tl >>> 16) & 0xff))
                + Math.abs(((t >>> 8) & 0xff) - ((tl >>> 8) & 0xff))
                + Math.abs((t & 0xff) - (tl & 0xff));
        int pt = Math.abs((l >>> 24) - (tl >>> 24))
                + Math.abs(((l >>> 16) & 0xff) - ((tl >>> 16) & 0xff))
                + Math.abs(((l >>> 8) & 0xff) - ((tl >>> 8) & 0xff))
                + Math.abs((l & 0xff) - (tl & 0xff));
        return pl < pt ? l : t;
    }

    private static int clampAddSubtractFull(int a, int b, int c) {
        return (clip255((a >>> 24) + (b >>> 24) - (c >>> 24)) << 24)
                | (clip255(((a >>> 16) & 0xff) + ((b >>> 16) & 0xff) - ((c >>> 16) & 0xff)) << 16)
                | (clip255(((a >>> 8) & 0xff) + ((b >>> 8) & 0xff) - ((c >>> 8) & 0xff)) << 8)
                | clip255((a & 0xff) + (b & 0xff) - (c & 0xff));
    }

    private static int halfStep(int a, int b) {
        return clip255(a + (a - b) / 2);
    }

    private static int clampAddSubtractHalf(int a, int b) {
        return (halfStep(a >>> 24, b >>> 24) << 24)
                | (halfStep((a >>> 16) & 0xff, (b >>> 16) & 0xff) << 16)
                | (halfStep((a >>> 8) & 0xff, (b >>> 8) & 0xff) << 8)
                | halfStep(a & 0xff, b & 0xff);
    }

    /**
     * Predictions for {@code count} interior pixels (x > 0, y > 0) of one row, starting at index i.
     * The switch sits outside the loop so each mode gets its own tight loop.
     */
    private static void predictRow(int mode, int[] p, int i, int w, int count, int[] out) {
        int t = i - w;
        switch (mode) {
            case 0:
                Arrays.fill(out, 0, count, 0xff000000);
                break;
            case 1:
                System.arraycopy(p, i - 1, out, 0, count);
                break;
            case 2:
                System.arraycopy(p, t, out, 0, count);
                break;
            case 3:
                System.arraycopy(p, t + 1, out, 0, count);
                break;
            case 4:
                System.arraycopy(p, t - 1, out, 0, count);
                break;
            case 5:
                for (int k = 0; k < count; k++) {
                    out[k] = average2(average2(p[i + k - 1], p[t + k + 1]), p[t + k]);
                }
                break;
            case 6:
                for (int k = 0; k < count; k++) {
                    out[k] = average2(p[i + k - 1], p[t + k - 1]);
                }
                break;
            case 7:
                for (int k = 0; k < count; k++) {
                    out[k] = average2(p[i + k - 1], p[t + k]);
                }
                break;
            case 8:
                for (int k = 0; k < count; k++) {
                    out[k] = average2(p[t + k - 1], p[t + k]);
                }
                break;
            case 9:
                for (int k = 0; k < count; k++) {
                    out[k] = average2(p[t + k], p[t + k + 1]);
                }
                break;
            case 10:
                for (int k = 0; k < count; k++) {
                    out[k] = average2(average2(p[i + k - 1], p[t + k - 1]), average2(p[t + k], p[t + k + 1]));
                }
                break;
            case 11:
                for (int k = 0; k < count; k++) {
                    out[k] = select(p[t + k], p[i + k - 1], p[t + k - 1]);
                }
                break;
            case 12:
                for (int k = 0; k < count; k++) {
                    out[k] = clampAddSubtractFull(p[i + k - 1], p[t + k], p[t + k - 1]);
                }
                break;
            default:
                for (int k = 0; k < count; k++) {
                    out[k] = clampAddSubtractHalf(average2(p[i + k - 1], p[t + k]), p[t + k - 1]);
                }
                break;
        }
    }

    /**
     * Picks a predictor per tile, writes the residuals into {@code out}, and returns the
     * predictor sub-image (mode in the green channel).
     */
    private static int[] applyPredictor(int[] p, int w, int h, int bits, int[] out) {
        int tw = tiles(w, bits);
        int th = tiles(h, bits);
        int size = 1 << bits;
        int[] modes = new int[tw * th];
        int[] pred = new int[size];
        CostModel model = new CostModel();

        for (int ty = 0; ty < th; ty++) {
            int y0 = ty << bits;
            int y1 = Math.min(h, y0 + size);
            for (int tx = 0; tx < tw; tx++) {
                int x0 = tx << bits;
                int x1 = Math.min(w, x0 + size);
                int ix0 = Math.max(1, x0);
                int count = x1 - ix0;
                int best = 0;
                if (y1 > 1 && count > 0) {
                    float bestCost = Float.MAX_VALUE;
                    for (int mode = 0; mode < 14; mode++) {
                        float cost = 0;
                        for (int y = Math.max(1, y0); y < y1 && cost < bestCost; y++) {
                            int i = y * w + ix0;
                            predictRow(mode, p, i, w, count, pred);
                            for (int k = 0; k < count; k++) {
                                cost += model.cost(subPixels(p[i + k], pred[k]));
                            }
                        }
                        if (cost < bestCost) {
                            bestCost = cost;
                            best = mode;
                        }
                    }
                }
                modes[ty * tw + tx] = 0xff000000 | (best << 8);
                for (int y = y0; y < y1; y++) {
                    int i = y * w + x0;
                    if (y == 0) {
                        for (int x = x0; x < x1; x++, i++) {
                            out[i] = subPixels(p[i], x == 0 ? 0xff000000 : p[i - 1]);
                        }
                    } else {
                        if (x0 == 0) {
                            out[i] = subPixels(p[i], p[i - w]);
                        }
                        if (count > 0) {
                            predictRow(best, p, y * w + ix0, w, count, pred);
                            for (int k = 0, j = y * w + ix0; k < count; k++, j++) {
                                out[j] = subPixels(p[j], pred[k]);
                            }
                        }
                    }
                    for (int j = y * w + x0, e = y * w + x1; j < e; j++) {
                        model.add(out[j]);
                    }
                }
            }
        }
        return modes;
    }

    /**
     * Adaptive estimate of how many bits a residual costs, learned from the residuals
     * already chosen. Every candidate codes the same number of symbols, so per-channel
     * totals cancel out; a constant offset keeps costs positive for early termination.
     */
    private static final class CostModel {
        private final float[] counts = new float[4 * 256];
        private final float[] bits = new float[4 * 256];

        CostModel() {
            for (int c = 0; c < 4; c++) {
                for (int v = 0; v < 256; v++) {
                    int signed = v < 128 ? v : 256 - v;
                    counts[c * 256 + v] = (float) (0.5 + 24 * Math.exp(-signed * 0.4));
                    bits[c * 256 + v] = (float) (32 - log2(counts[c * 256 + v]));
                }
            }
        }

        float cost(int px) {
            return bits[px >>> 24] + bits[256 + ((px >>> 16) & 0xff)]
                    + bits[512 + ((px >>> 8) & 0xff)] + bits[768 + (px & 0xff)];
        }

        void add(int px) {
            bump(px >>> 24);
            bump(256 + ((px >>> 16) & 0xff));
            bump(512 + ((px >>> 8) & 0xff));
            bump(768 + (px & 0xff));
        }

        void addByte(int channel, int v) {
            bump(channel * 256 + v);
        }

        float byteCost(int channel, int v) {
            return bits[channel * 256 + v];
        }

        private void bump(int k) {
            counts[k] += 1;
            bits[k] = (float) (32 - log2(counts[k]));
        }
    }

    private static int colorTransformDelta(int multiplier, int color) {
        return ((byte) multiplier * (byte) color) >> 5;
    }

    /**
     * Applies the cross-color transform in place: per tile, red and blue are decorrelated
     * from green, and blue from red. Returns the multiplier sub-image.
     */
    private static int[] applyCrossColor(int[] p, int w, int h, int bits) {
        int tw = tiles(w, bits);
        int th = tiles(h, bits);
        int[] out = new int[tw * th];
        CostModel model = new CostModel();
        int[] histo = new int[256];
        int prevG2R = 0;
        int prevG2B = 0;
        int prevR2B = 0;

        for (int ty = 0; ty < th; ty++) {
            int y0 = ty << bits;
            int y1 = Math.min(h, y0 + (1 << bits));
            for (int tx = 0; tx < tw; tx++) {
                int x0 = tx << bits;
                int x1 = Math.min(w, x0 + (1 << bits));

                int g2r = searchMultiplier(p, w, x0, x1, y0, y1, model, histo, 0, prevG2R, 0);
                int g2b = searchMultiplier(p, w, x0, x1, y0, y1, model, histo, 1, prevG2B, 0);
                int r2b = searchMultiplier(p, w, x0, x1, y0, y1, model, histo, 2, prevR2B, g2b);

                prevG2R = g2r;
                prevG2B = g2b;
                prevR2B = r2b;
                out[ty * tw + tx] = 0xff000000 | (r2b << 16) | (g2b << 8) | g2r;

                for (int y = y0; y < y1; y++) {
                    int i = y * w + x0;
                    for (int x = x0; x < x1; x++, i++) {
                        int px = p[i];
                        int g = (px >>> 8) & 0xff;
                        int r = (px >>> 16) & 0xff;
                        int b = px & 0xff;
                        int nr = (r - colorTransformDelta(g2r, g)) & 0xff;
                        int nb = (b - colorTransformDelta(g2b, g) - colorTransformDelta(r2b, r)) & 0xff;
                        p[i] = (px & 0xff00ff00) | (nr << 16) | nb;
                        model.addByte(1, nr);
                        model.addByte(3, nb);
                    }
                }
            }
        }
        return out;
    }

    /**
     * Hill-climbs one multiplier for a tile. {@code which}: 0 = green_to_red,
     * 1 = green_to_blue (red_to_blue = 0), 2 = red_to_blue (with {@code g2b} fixed).
     */
    private static int searchMultiplier(int[] p, int w, int x0, int x1, int y0, int y1,
                                        CostModel model, int[] histo, int which, int prev, int g2b) {
        int best = 0;
        float bestCost = multiplierCost(p, w, x0, x1, y0, y1, model, histo, which, 0, g2b) - 1;
        if (prev != 0) {
            float c = multiplierCost(p, w, x0, x1, y0, y1, model, histo, which, prev, g2b) - 2;
            if (c < bestCost) {
                bestCost = c;
                best = (byte) prev;
            }
        }
        for (int delta = 16; delta >= 1; delta >>= 1) {
            int center = best;
            for (int sign = -1; sign <= 1; sign += 2) {
                int m = center + sign * delta;
                if (m < -128 || m > 127) {
                    continue;
                }
                float c = multiplierCost(p, w, x0, x1, y0, y1, model, histo, which, m & 0xff, g2b);
                if (c < bestCost) {
                    bestCost = c;
                    best = m;
                }
            }
        }
        return best & 0xff;
    }

    private static float multiplierCost(int[] p, int w, int x0, int x1, int y0, int y1,
                                        CostModel model, int[] histo, int which, int mult, int g2b) {
        Arrays.fill(histo, 0);
        for (int y = y0; y < y1; y++) {
            int i = y * w + x0;
            for (int x = x0; x < x1; x++, i++) {
                int px = p[i];
                int v;
                if (which == 0) {
                    v = ((px >>> 16) - colorTransformDelta(mult, px >>> 8)) & 0xff;
                } else if (which == 1) {
                    v = (px - colorTransformDelta(mult, px >>> 8)) & 0xff;
                } else {
                    v = (px - colorTransformDelta(g2b, px >>> 8) - colorTransformDelta(mult, px >>> 16)) & 0xff;
                }
                histo[v]++;
            }
        }
        int channel = which == 0 ? 1 : 3;
        float cost = 0;
        for (int v = 0; v < 256; v++) {
            if (histo[v] != 0) {
                cost += histo[v] * model.byteCost(channel, v);
            }
        }
        return cost;
    }

    // ------------------------------------------------------------------ entropy coding

    /** Writes a transform sub-image: no color cache, one prefix-code group, literals only. */
    private static void writeSubImage(BitWriter bw, int[] px) {
        bw.put(0, 1);
        int[] green = new int[NUM_LITERAL_CODES + NUM_LENGTH_CODES];
        int[] red = new int[256];
        int[] blue = new int[256];
        int[] alpha = new int[256];
        for (int p : px) {
            green[(p >>> 8) & 0xff]++;
            red[(p >>> 16) & 0xff]++;
            blue[p & 0xff]++;
            alpha[p >>> 24]++;
        }
        HuffmanCode g = HuffmanCode.build(green);
        HuffmanCode r = HuffmanCode.build(red);
        HuffmanCode b = HuffmanCode.build(blue);
        HuffmanCode a = HuffmanCode.build(alpha);
        HuffmanCode d = HuffmanCode.build(new int[NUM_DISTANCE_CODES]);
        g.store(bw);
        r.store(bw);
        b.store(bw);
        a.store(bw);
        d.store(bw);
        for (int p : px) {
            g.write(bw, (p >>> 8) & 0xff);
            r.write(bw, (p >>> 16) & 0xff);
            b.write(bw, p & 0xff);
            a.write(bw, p >>> 24);
        }
    }

    /**
     * Token stream: for each token, {@code len[k] > 0} is a copy of that length with
     * {@code val[k]} = pixel distance; {@code len[k] == 0} is a literal pixel {@code val[k]};
     * {@code len[k] == -1} is a color-cache hit with {@code val[k]} = cache index.
     */
    private static final class Tokens {
        final int[] len;
        final int[] val;
        int count;

        Tokens(int capacity) {
            len = new int[capacity];
            val = new int[capacity];
        }

        void add(int l, int v) {
            len[count] = l;
            val[count] = v;
            count++;
        }
    }

    /**
     * Symbol layout of one prefix-code group's histogram: green (literal green, length
     * prefixes, cache indices), then red, blue, alpha and distance prefixes.
     */
    private static final class Layout {
        final int green;
        final int red;
        final int blue;
        final int alpha;
        final int dist;
        final int size;

        Layout(int cacheSize) {
            green = NUM_LITERAL_CODES + NUM_LENGTH_CODES + cacheSize;
            red = green;
            blue = red + 256;
            alpha = blue + 256;
            dist = alpha + 256;
            size = dist + NUM_DISTANCE_CODES;
        }

        int[] starts() {
            return new int[]{0, red, blue, alpha, dist, size};
        }
    }

    private static void writeMainImage(BitWriter bw, int[] px, int w, int h) {
        int[] distMap = buildDistanceMap(w);
        Tokens t = backwardReferences(px, w);
        try {
            t = optimalParse(px, w, distMap, t);
        } catch (OutOfMemoryError e) {
            // Not enough memory for the cost tables of a huge image: keep the greedy parse,
            // which is only slightly larger.
        }
        int cacheBits = chooseCacheBits(t, px, distMap);
        int cacheSize = cacheBits > 0 ? 1 << cacheBits : 0;
        applyCache(t, px, cacheBits);
        Layout layout = new Layout(cacheSize);

        // Symbols per token: s0 is always a green-alphabet symbol; s1 is the distance
        // prefix for copies. Literals keep their pixel in t.val.
        int[] sym = new int[t.count];
        int[] dcode = new int[t.count];
        int histoBits = histogramBits(w, h);
        int tw = tiles(w, histoBits);
        int[] tileOf = new int[t.count];
        int pos = 0;
        for (int k = 0; k < t.count; k++) {
            int l = t.len[k];
            tileOf[k] = ((pos / w) >> histoBits) * tw + ((pos % w) >> histoBits);
            if (l > 0) {
                dcode[k] = distanceCode(distMap, t.val[k]);
                sym[k] = NUM_LITERAL_CODES + prefixCode(l);
                pos += l;
            } else if (l < 0) {
                sym[k] = NUM_LITERAL_CODES + NUM_LENGTH_CODES + t.val[k];
                pos++;
            } else {
                sym[k] = (t.val[k] >>> 8) & 0xff;
                pos++;
            }
        }

        int numTiles = tw * tiles(h, histoBits);
        int[] groupOfTile = new int[numTiles];
        int numGroups = clusterTiles(t, sym, dcode, tileOf, numTiles, layout, groupOfTile);

        bw.put(cacheBits > 0 ? 1 : 0, 1);
        if (cacheBits > 0) {
            bw.put(cacheBits, 4);
        }
        if (numGroups > 1) {
            bw.put(1, 1);
            bw.put(histoBits - 2, 3);
            int[] entropyImage = new int[numTiles];
            for (int k = 0; k < numTiles; k++) {
                int g = groupOfTile[k];
                entropyImage[k] = 0xff000000 | ((g >> 8) << 16) | ((g & 0xff) << 8);
            }
            writeSubImage(bw, entropyImage);
        } else {
            bw.put(0, 1);
        }

        // Final per-group histograms and codes.
        int[][] hist = new int[numGroups][layout.size];
        for (int k = 0; k < t.count; k++) {
            addToken(hist[groupOfTile[tileOf[k]]], t, sym, dcode, k, layout);
        }
        HuffmanCode[][] codes = new HuffmanCode[numGroups][];
        int[] starts = layout.starts();
        for (int g = 0; g < numGroups; g++) {
            codes[g] = new HuffmanCode[5];
            for (int a = 0; a < 5; a++) {
                codes[g][a] = HuffmanCode.build(Arrays.copyOfRange(hist[g], starts[a], starts[a + 1]));
                codes[g][a].store(bw);
            }
        }

        for (int k = 0; k < t.count; k++) {
            HuffmanCode[] c = codes[groupOfTile[tileOf[k]]];
            int l = t.len[k];
            c[0].write(bw, sym[k]);
            if (l == 0) {
                int v = t.val[k];
                c[1].write(bw, (v >>> 16) & 0xff);
                c[2].write(bw, v & 0xff);
                c[3].write(bw, v >>> 24);
            } else if (l > 0) {
                writeExtraBits(bw, sym[k] - NUM_LITERAL_CODES, l);
                int dp = prefixCode(dcode[k]);
                c[4].write(bw, dp);
                writeExtraBits(bw, dp, dcode[k]);
            }
        }
    }

    private static void addToken(int[] hist, Tokens t, int[] sym, int[] dcode, int k, Layout layout) {
        hist[sym[k]]++;
        int l = t.len[k];
        if (l == 0) {
            int v = t.val[k];
            hist[layout.red + ((v >>> 16) & 0xff)]++;
            hist[layout.blue + (v & 0xff)]++;
            hist[layout.alpha + (v >>> 24)]++;
        } else if (l > 0) {
            hist[layout.dist + prefixCode(dcode[k])]++;
        }
    }

    /** Entropy-image tile size: as fine as possible while keeping at most ~2600 tiles. */
    private static int histogramBits(int w, int h) {
        int bits = 4;
        while (bits < 9 && tiles(w, bits) * tiles(h, bits) > 2600) {
            bits++;
        }
        return bits;
    }

    // ------------------------------------------------------------------ clustering

    private static final int MAX_INITIAL_CLUSTERS = 40;

    /**
     * Groups entropy-image tiles with similar statistics so each group gets its own
     * prefix codes. Seeds clusters by bits-per-token, refines with k-means style
     * reassignment, then greedily merges clusters while that lowers the estimated size.
     *
     * @return the number of groups; {@code groupOfTile} is filled with 0..groups-1
     */
    private static int clusterTiles(Tokens t, int[] sym, int[] dcode, int[] tileOf, int numTiles,
                                    Layout layout, int[] groupOfTile) {
        // Bucket tokens by tile.
        int[] tileStart = new int[numTiles + 1];
        for (int k = 0; k < t.count; k++) {
            tileStart[tileOf[k] + 1]++;
        }
        for (int k = 0; k < numTiles; k++) {
            tileStart[k + 1] += tileStart[k];
        }
        int[] order = new int[t.count];
        int[] fill = Arrays.copyOf(tileStart, numTiles);
        for (int k = 0; k < t.count; k++) {
            order[fill[tileOf[k]]++] = k;
        }
        int nonEmpty = 0;
        for (int k = 0; k < numTiles; k++) {
            if (tileStart[k + 1] > tileStart[k]) {
                nonEmpty++;
            }
        }
        int clusters = Math.min(MAX_INITIAL_CLUSTERS, nonEmpty / 2);
        if (clusters < 2) {
            Arrays.fill(groupOfTile, 0);
            return 1;
        }

        // Seed: sort tiles by their bits-per-token under the global code, cut into quantiles.
        int[] global = new int[layout.size];
        for (int k = 0; k < t.count; k++) {
            addToken(global, t, sym, dcode, k, layout);
        }
        float[] globalBits = bitTable(global, layout);
        long[] keyed = new long[nonEmpty];
        int ne = 0;
        for (int tile = 0; tile < numTiles; tile++) {
            int s = tileStart[tile];
            int e = tileStart[tile + 1];
            if (e > s) {
                float cost = tileCost(globalBits, t, sym, dcode, order, s, e, layout);
                int perToken = (int) Math.min(1 << 20, cost * 256 / (e - s));
                keyed[ne++] = ((long) perToken << 32) | tile;
            }
        }
        Arrays.sort(keyed);
        for (int k = 0; k < nonEmpty; k++) {
            groupOfTile[(int) keyed[k]] = (int) ((long) k * clusters / nonEmpty);
        }

        for (int iter = 0; iter < 2; iter++) {
            clusters = reassign(t, sym, dcode, order, tileStart, numTiles, layout, groupOfTile, clusters);
        }

        // Greedy merging of the cluster pair that saves the most bits.
        int[][] hist = buildClusterHistograms(t, sym, dcode, order, tileStart, numTiles, layout, groupOfTile, clusters);
        double[] cost = new double[clusters];
        boolean[] alive = new boolean[clusters];
        for (int c = 0; c < clusters; c++) {
            cost[c] = histogramCost(hist[c], null, layout);
            alive[c] = true;
        }
        double[][] gain = new double[clusters][clusters];
        for (int a = 0; a < clusters; a++) {
            for (int b = a + 1; b < clusters; b++) {
                gain[a][b] = histogramCost(hist[a], hist[b], layout) - cost[a] - cost[b];
            }
        }
        int[] remap = new int[clusters];
        for (int c = 0; c < clusters; c++) {
            remap[c] = c;
        }
        while (true) {
            int ba = -1;
            int bb = -1;
            double bestGain = 0;
            for (int a = 0; a < clusters; a++) {
                if (!alive[a]) {
                    continue;
                }
                for (int b = a + 1; b < clusters; b++) {
                    if (alive[b] && gain[a][b] < bestGain) {
                        bestGain = gain[a][b];
                        ba = a;
                        bb = b;
                    }
                }
            }
            if (ba < 0) {
                break;
            }
            for (int s = 0; s < layout.size; s++) {
                hist[ba][s] += hist[bb][s];
            }
            alive[bb] = false;
            for (int c = 0; c < clusters; c++) {
                if (remap[c] == bb) {
                    remap[c] = ba;
                }
            }
            cost[ba] = histogramCost(hist[ba], null, layout);
            for (int c = 0; c < clusters; c++) {
                if (alive[c] && c != ba) {
                    int a = Math.min(c, ba);
                    int b = Math.max(c, ba);
                    gain[a][b] = histogramCost(hist[a], hist[b], layout) - cost[a] - cost[b];
                }
            }
        }
        for (int tile = 0; tile < numTiles; tile++) {
            groupOfTile[tile] = remap[groupOfTile[tile]];
        }
        clusters = compact(groupOfTile, clusters);
        if (clusters > 1) {
            clusters = reassign(t, sym, dcode, order, tileStart, numTiles, layout, groupOfTile, clusters);
        }
        return clusters;
    }

    /** One k-means step: rebuild cluster statistics, move each tile to its cheapest cluster. */
    private static int reassign(Tokens t, int[] sym, int[] dcode, int[] order, int[] tileStart, int numTiles,
                                Layout layout, int[] groupOfTile, int clusters) {
        int[][] hist = buildClusterHistograms(t, sym, dcode, order, tileStart, numTiles, layout, groupOfTile, clusters);
        float[][] bits = new float[clusters][];
        for (int c = 0; c < clusters; c++) {
            bits[c] = bitTable(hist[c], layout);
        }
        for (int tile = 0; tile < numTiles; tile++) {
            int s = tileStart[tile];
            int e = tileStart[tile + 1];
            if (e == s) {
                continue;
            }
            int best = groupOfTile[tile];
            float bestCost = tileCost(bits[best], t, sym, dcode, order, s, e, layout);
            for (int c = 0; c < clusters; c++) {
                if (c != best) {
                    float cost = tileCost(bits[c], t, sym, dcode, order, s, e, layout);
                    if (cost < bestCost) {
                        bestCost = cost;
                        best = c;
                    }
                }
            }
            groupOfTile[tile] = best;
        }
        return compact(groupOfTile, clusters);
    }

    /** Renumbers groups so that only used ones remain, numbered 0..n-1. */
    private static int compact(int[] groupOfTile, int clusters) {
        int[] map = new int[clusters];
        Arrays.fill(map, -1);
        int n = 0;
        for (int k = 0; k < groupOfTile.length; k++) {
            int g = groupOfTile[k];
            if (map[g] < 0) {
                map[g] = n++;
            }
            groupOfTile[k] = map[g];
        }
        return Math.max(n, 1);
    }

    private static int[][] buildClusterHistograms(Tokens t, int[] sym, int[] dcode, int[] order, int[] tileStart,
                                                  int numTiles, Layout layout, int[] groupOfTile, int clusters) {
        int[][] hist = new int[clusters][layout.size];
        for (int tile = 0; tile < numTiles; tile++) {
            int[] h = hist[groupOfTile[tile]];
            for (int j = tileStart[tile]; j < tileStart[tile + 1]; j++) {
                addToken(h, t, sym, dcode, order[j], layout);
            }
        }
        return hist;
    }

    /** Bits per symbol under a histogram's code; unseen symbols get a penalty. */
    private static float[] bitTable(int[] hist, Layout layout) {
        float[] bits = new float[layout.size];
        int[] starts = layout.starts();
        for (int a = 0; a < 5; a++) {
            long total = 0;
            for (int s = starts[a]; s < starts[a + 1]; s++) {
                total += hist[s];
            }
            double lt = log2(total + 1);
            for (int s = starts[a]; s < starts[a + 1]; s++) {
                bits[s] = (float) (hist[s] > 0 ? lt - log2(hist[s]) : lt + 6);
            }
        }
        return bits;
    }

    private static float tileCost(float[] bits, Tokens t, int[] sym, int[] dcode, int[] order, int s, int e,
                                  Layout layout) {
        float cost = 0;
        for (int j = s; j < e; j++) {
            int k = order[j];
            cost += bits[sym[k]];
            int l = t.len[k];
            if (l == 0) {
                int v = t.val[k];
                cost += bits[layout.red + ((v >>> 16) & 0xff)] + bits[layout.blue + (v & 0xff)]
                        + bits[layout.alpha + (v >>> 24)];
            } else if (l > 0) {
                cost += bits[layout.dist + prefixCode(dcode[k])];
            }
        }
        return cost;
    }

    /** Estimated bits to code a histogram (or the sum of two) including its code description. */
    private static double histogramCost(int[] a, int[] b, Layout layout) {
        int[] starts = layout.starts();
        double cost = 0;
        for (int part = 0; part < 5; part++) {
            long total = 0;
            double sum = 0;
            int used = 0;
            for (int s = starts[part]; s < starts[part + 1]; s++) {
                int c = b == null ? a[s] : a[s] + b[s];
                if (c > 0) {
                    total += c;
                    sum += xlog2x(c);
                    used++;
                }
            }
            if (used > 1) {
                cost += xlog2x(total) - sum + 30 + used * 4.0;
            } else {
                cost += 8;
            }
        }
        return cost;
    }

    private static final double[] XLOG2X = new double[4096];

    static {
        for (int k = 1; k < XLOG2X.length; k++) {
            XLOG2X[k] = k * log2(k);
        }
    }

    private static double xlog2x(long v) {
        return v < XLOG2X.length ? XLOG2X[(int) v] : v * log2(v);
    }

    // ------------------------------------------------------------------ color cache

    private static int chooseCacheBits(Tokens t, int[] px, int[] distMap) {
        int bestBits = 0;
        double bestCost = Double.MAX_VALUE;
        for (int bits = 0; bits <= MAX_CACHE_BITS; bits++) {
            double cost = cacheCost(t, px, bits);
            if (cost < bestCost) {
                bestCost = cost;
                bestBits = bits;
            }
        }
        return bestBits;
    }

    /** Estimated literal/cache coding cost with a given cache size (copies cost the same either way). */
    private static double cacheCost(Tokens t, int[] px, int bits) {
        int cacheSize = bits > 0 ? 1 << bits : 0;
        int[] green = new int[NUM_LITERAL_CODES + NUM_LENGTH_CODES + cacheSize];
        int[] red = new int[256];
        int[] blue = new int[256];
        int[] alpha = new int[256];
        int[] cache = bits > 0 ? new int[cacheSize] : null;
        int shift = 32 - bits;
        int pos = 0;
        for (int k = 0; k < t.count; k++) {
            int l = t.len[k];
            if (l == 0) {
                int v = t.val[k];
                if (cache != null) {
                    int key = (0x1e35a7bd * v) >>> shift;
                    if (cache[key] == v) {
                        green[NUM_LITERAL_CODES + NUM_LENGTH_CODES + key]++;
                        pos++;
                        continue;
                    }
                    cache[key] = v;
                }
                green[(v >>> 8) & 0xff]++;
                red[(v >>> 16) & 0xff]++;
                blue[v & 0xff]++;
                alpha[v >>> 24]++;
                pos++;
            } else {
                green[NUM_LITERAL_CODES + prefixCode(l)]++;
                if (cache != null) {
                    for (int e = pos + l; pos < e; pos++) {
                        int c = px[pos];
                        cache[(0x1e35a7bd * c) >>> shift] = c;
                    }
                } else {
                    pos += l;
                }
            }
        }
        return entropyBits(green) + entropyBits(red) + entropyBits(blue) + entropyBits(alpha) + cacheSize * 0.5;
    }

    /** Rewrites literals that hit the color cache into cache tokens. */
    private static void applyCache(Tokens t, int[] px, int bits) {
        if (bits == 0) {
            return;
        }
        int[] cache = new int[1 << bits];
        int shift = 32 - bits;
        int pos = 0;
        for (int k = 0; k < t.count; k++) {
            int l = t.len[k];
            if (l == 0) {
                int v = t.val[k];
                int key = (0x1e35a7bd * v) >>> shift;
                if (cache[key] == v) {
                    t.len[k] = -1;
                    t.val[k] = key;
                } else {
                    cache[key] = v;
                }
                pos++;
            } else {
                for (int e = pos + l; pos < e; pos++) {
                    int c = px[pos];
                    cache[(0x1e35a7bd * c) >>> shift] = c;
                }
            }
        }
    }

    private static double entropyBits(int[] h) {
        long total = 0;
        double sum = 0;
        int used = 0;
        for (int c : h) {
            if (c > 0) {
                total += c;
                sum += xlog2x(c);
                used++;
            }
        }
        return used <= 1 ? 0 : xlog2x(total) - sum + used * 4;
    }

    // ------------------------------------------------------------------ length / distance codes

    /** Prefix code for a length or distance code value {@code v >= 1}. */
    static int prefixCode(int v) {
        int d = v - 1;
        if (d < 4) {
            return d;
        }
        int hb = 31 - Integer.numberOfLeadingZeros(d);
        return 2 * hb + ((d >>> (hb - 1)) & 1);
    }

    private static int extraBitCount(int prefix) {
        return prefix < 4 ? 0 : (prefix - 2) >> 1;
    }

    private static void writeExtraBits(BitWriter bw, int prefix, int v) {
        int n = extraBitCount(prefix);
        if (n > 0) {
            bw.put((v - 1) & ((1 << n) - 1), n);
        }
    }

    /** Maps short pixel distances to the spec's 2D neighbourhood codes (1..120); 0 = none. */
    private static int[] buildDistanceMap(int w) {
        int[] map = new int[7 * w + 9];
        for (int k = 0; k < 120; k++) {
            int d = DISTANCE_MAP[2 * k] + DISTANCE_MAP[2 * k + 1] * w;
            if (d < 1) {
                d = 1;
            }
            if (d < map.length && map[d] == 0) {
                map[d] = k + 1;
            }
        }
        return map;
    }

    private static int distanceCode(int[] map, int dist) {
        if (dist < map.length && map[dist] != 0) {
            return map[dist];
        }
        return dist + 120;
    }

    // ------------------------------------------------------------------ LZ77

    private static final int HASH_BITS = 18;
    private static final int MAX_CHAIN = 32;
    private static final int MIN_MATCH = 4;

    private static int hashPair(int a, int b) {
        return ((a * 0x9E3779B1) ^ (b * 0x85EBCA77) ^ (b >>> 7)) * 0xC2B2AE3D >>> (32 - HASH_BITS);
    }

    private static int matchLength(int[] px, int i, int j, int max) {
        int l = 0;
        while (l < max && px[i + l] == px[j + l]) {
            l++;
        }
        return l;
    }

    /** Greedy LZ77 with one step of lazy matching, using hash chains plus explicit RLE/row-above checks. */
    private static Tokens backwardReferences(int[] px, int w) {
        int n = px.length;
        Tokens t = new Tokens(n);
        int[] head = new int[1 << HASH_BITS];
        Arrays.fill(head, -1);
        int[] prev = new int[n];
        int[] found = new int[2];

        int i = 0;
        int inserted = 0;
        while (i < n) {
            for (; inserted < i && inserted < n - 1; inserted++) {
                int hv = hashPair(px[inserted], px[inserted + 1]);
                prev[inserted] = head[hv];
                head[hv] = inserted;
            }
            findMatch(px, w, i, head, prev, found);
            int len = found[0];
            if (len < MIN_MATCH) {
                t.add(0, px[i]);
                i++;
                continue;
            }
            int dist = found[1];
            if (len < MAX_COPY_LENGTH && i + 1 < n) {
                // Lazy step: if the next position starts a clearly longer match, emit a literal first.
                for (; inserted < i + 1 && inserted < n - 1; inserted++) {
                    int hv = hashPair(px[inserted], px[inserted + 1]);
                    prev[inserted] = head[hv];
                    head[hv] = inserted;
                }
                findMatch(px, w, i + 1, head, prev, found);
                if (found[0] > len + 1) {
                    t.add(0, px[i]);
                    i++;
                    len = found[0];
                    dist = found[1];
                }
            }
            t.add(len, dist);
            i += len;
        }
        return t;
    }

    /**
     * Cost-based parse: estimates symbol costs from an earlier parse, then uses dynamic
     * programming over pixel positions to choose between literals and copies.
     */
    private static Tokens optimalParse(int[] px, int w, int[] distMap, Tokens model) {
        int n = px.length;
        int[] hg = new int[NUM_LITERAL_CODES + NUM_LENGTH_CODES];
        int[] hr = new int[256];
        int[] hb = new int[256];
        int[] ha = new int[256];
        int[] hd = new int[NUM_DISTANCE_CODES];
        for (int k = 0; k < model.count; k++) {
            int l = model.len[k];
            int v = model.val[k];
            if (l == 0) {
                hg[(v >>> 8) & 0xff]++;
                hr[(v >>> 16) & 0xff]++;
                hb[v & 0xff]++;
                ha[v >>> 24]++;
            } else {
                hg[NUM_LITERAL_CODES + prefixCode(l)]++;
                hd[prefixCode(distanceCode(distMap, v))]++;
            }
        }
        float[] bg = symbolBits(hg);
        float[] br = symbolBits(hr);
        float[] bb = symbolBits(hb);
        float[] ba = symbolBits(ha);
        float[] bd = symbolBits(hd);
        float[] lenCost = new float[MAX_COPY_LENGTH + 1];
        for (int l = 1; l <= MAX_COPY_LENGTH; l++) {
            int lp = prefixCode(l);
            lenCost[l] = bg[NUM_LITERAL_CODES + lp] + extraBitCount(lp);
        }

        float[] cost = new float[n + 1];
        Arrays.fill(cost, Float.MAX_VALUE);
        cost[0] = 0;
        int[] fromLen = new int[n + 1];
        int[] fromDist = new int[n + 1];
        int[] head = new int[1 << HASH_BITS];
        Arrays.fill(head, -1);
        int[] prev = new int[n];
        int[] found = new int[2];
        int prevLen = 0;
        int prevDist = 0;

        for (int i = 0; i < n; i++) {
            if (i >= 1 && i < n) {
                int ins = i - 1;
                int hv = hashPair(px[ins], px[ins + 1]);
                prev[ins] = head[hv];
                head[hv] = ins;
            }
            float c = cost[i];
            int v = px[i];
            float lc = c + bg[(v >>> 8) & 0xff] + br[(v >>> 16) & 0xff] + bb[v & 0xff] + ba[v >>> 24];
            if (lc < cost[i + 1]) {
                cost[i + 1] = lc;
                fromLen[i + 1] = 0;
            }

            int len;
            int dist;
            if (prevLen > 16) {
                // Inside a long match: the same distance still matches, just extend it.
                dist = prevDist;
                len = prevLen - 1;
                int max = Math.min(MAX_COPY_LENGTH, n - i);
                while (len < max && px[i + len] == px[i + len - dist]) {
                    len++;
                }
            } else {
                findMatch(px, w, i, head, prev, found);
                len = found[0];
                dist = found[1];
            }
            prevLen = len;
            prevDist = dist;
            if (len >= MIN_MATCH) {
                int dp = prefixCode(distanceCode(distMap, dist));
                float base = c + bd[dp] + extraBitCount(dp);
                int lim = Math.min(len, 32);
                for (int l = MIN_MATCH; l <= lim; l++) {
                    float cc = base + lenCost[l];
                    if (cc < cost[i + l]) {
                        cost[i + l] = cc;
                        fromLen[i + l] = l;
                        fromDist[i + l] = dist;
                    }
                }
                if (len > lim) {
                    float cc = base + lenCost[len];
                    if (cc < cost[i + len]) {
                        cost[i + len] = cc;
                        fromLen[i + len] = len;
                        fromDist[i + len] = dist;
                    }
                }
            }
        }

        int count = 0;
        for (int i = n; i > 0; ) {
            int l = fromLen[i];
            i -= l == 0 ? 1 : l;
            count++;
        }
        Tokens t = new Tokens(count);
        t.count = count;
        int k = count;
        for (int i = n; i > 0; ) {
            int l = fromLen[i];
            k--;
            if (l == 0) {
                t.len[k] = 0;
                t.val[k] = px[i - 1];
                i--;
            } else {
                t.len[k] = l;
                t.val[k] = fromDist[i];
                i -= l;
            }
        }
        return t;
    }

    /** Bits per symbol for a histogram, with a penalty for symbols never seen. */
    private static float[] symbolBits(int[] h) {
        long total = 0;
        for (int c : h) {
            total += c;
        }
        double lt = log2(total + 1);
        float[] bits = new float[h.length];
        for (int s = 0; s < h.length; s++) {
            bits[s] = (float) (h[s] > 0 ? lt - log2(h[s]) : lt + 2);
        }
        return bits;
    }

    private static void findMatch(int[] px, int w, int i, int[] head, int[] prev, int[] out) {
        int n = px.length;
        int max = Math.min(MAX_COPY_LENGTH, n - i);
        int bestLen = 0;
        int bestDist = 0;
        if (max >= MIN_MATCH) {
            if (i >= 1) {
                int l = matchLength(px, i, i - 1, max);
                if (l > bestLen) {
                    bestLen = l;
                    bestDist = 1;
                }
            }
            if (i >= w && bestLen < max) {
                int l = matchLength(px, i, i - w, max);
                if (l > bestLen) {
                    bestLen = l;
                    bestDist = w;
                }
            }
            if (bestLen < max && i + 1 < n) {
                int cand = head[hashPair(px[i], px[i + 1])];
                int chain = MAX_CHAIN;
                int minPos = i - WINDOW_SIZE;
                while (cand >= 0 && cand > minPos && chain-- > 0) {
                    if (cand < i && px[cand + bestLen] == px[i + bestLen]) {
                        int l = matchLength(px, i, cand, max);
                        // A far match needs to be noticeably longer to pay for its distance bits.
                        if (l > bestLen + 1 || (l > bestLen && i - cand < 8 * w)) {
                            bestLen = l;
                            bestDist = i - cand;
                            if (l == max) {
                                break;
                            }
                        }
                    }
                    cand = prev[cand];
                }
            }
        }
        out[0] = bestLen;
        out[1] = bestDist;
    }

    // ------------------------------------------------------------------ Huffman codes

    private static final class HuffmanCode {
        final int[] lengths;
        final int[] codes;
        /** Number of symbols with a non-zero length. A single-symbol code is written with zero bits. */
        final int used;

        private HuffmanCode(int[] lengths) {
            this.lengths = lengths;
            this.codes = canonicalCodes(lengths, MAX_HUFFMAN_BITS);
            int u = 0;
            for (int l : lengths) {
                if (l > 0) {
                    u++;
                }
            }
            this.used = u;
        }

        static HuffmanCode build(int[] freq) {
            return new HuffmanCode(buildLengths(freq, MAX_HUFFMAN_BITS));
        }

        void write(BitWriter bw, int symbol) {
            if (used > 1) {
                bw.put(codes[symbol], lengths[symbol]);
            }
        }

        /** Writes this code's description (simple or normal form) to the bitstream. */
        void store(BitWriter bw) {
            int s0 = -1;
            int s1 = -1;
            for (int s = 0; s < lengths.length; s++) {
                if (lengths[s] > 0) {
                    if (s0 < 0) {
                        s0 = s;
                    } else if (s1 < 0) {
                        s1 = s;
                    }
                }
            }
            if (used == 0) {
                bw.put(1, 1); // simple code, one symbol, 1-bit symbol 0
                bw.put(0, 1);
                bw.put(0, 1);
                bw.put(0, 1);
                return;
            }
            if (used <= 2 && s0 < 256 && s1 < 256) {
                bw.put(1, 1);
                bw.put(used - 1, 1);
                if (s0 <= 1) {
                    bw.put(0, 1);
                    bw.put(s0, 1);
                } else {
                    bw.put(1, 1);
                    bw.put(s0, 8);
                }
                if (used == 2) {
                    bw.put(s1, 8);
                }
                return;
            }
            bw.put(0, 1);
            storeFull(bw);
        }

        private void storeFull(BitWriter bw) {
            int n = lengths.length;
            int[] tokCode = new int[n];
            int[] tokExtra = new int[n];
            int nt = 0;
            int prevNonZero = 8;
            int i = 0;
            while (i < n) {
                int v = lengths[i];
                int run = 1;
                while (i + run < n && lengths[i + run] == v) {
                    run++;
                }
                i += run;
                if (v == 0) {
                    while (run >= 11) {
                        int r = Math.min(run, 138);
                        tokCode[nt] = 18;
                        tokExtra[nt++] = r - 11;
                        run -= r;
                    }
                    if (run >= 3) {
                        tokCode[nt] = 17;
                        tokExtra[nt++] = run - 3;
                        run = 0;
                    }
                    while (run-- > 0) {
                        tokCode[nt++] = 0;
                    }
                } else {
                    if (v != prevNonZero) {
                        tokCode[nt++] = v;
                        prevNonZero = v;
                        run--;
                    }
                    while (run >= 3) {
                        int r = Math.min(run, 6);
                        tokCode[nt] = 16;
                        tokExtra[nt++] = r - 3;
                        run -= r;
                    }
                    while (run-- > 0) {
                        tokCode[nt++] = v;
                    }
                }
            }

            int[] freq = new int[19];
            for (int k = 0; k < nt; k++) {
                freq[tokCode[k]]++;
            }
            int[] clLengths = buildLengths(freq, MAX_CODE_LENGTH_BITS);
            int[] clCodes = canonicalCodes(clLengths, MAX_CODE_LENGTH_BITS);
            int clUsed = 0;
            for (int l : clLengths) {
                if (l > 0) {
                    clUsed++;
                }
            }

            int toStore = 19;
            while (toStore > 4 && clLengths[CODE_LENGTH_ORDER[toStore - 1]] == 0) {
                toStore--;
            }
            bw.put(toStore - 4, 4);
            for (int k = 0; k < toStore; k++) {
                bw.put(clLengths[CODE_LENGTH_ORDER[k]], 3);
            }
            bw.put(0, 1); // no trimmed length: code lengths for the whole alphabet follow

            for (int k = 0; k < nt; k++) {
                int c = tokCode[k];
                if (clUsed > 1) {
                    bw.put(clCodes[c], clLengths[c]);
                }
                if (c == 16) {
                    bw.put(tokExtra[k], 2);
                } else if (c == 17) {
                    bw.put(tokExtra[k], 3);
                } else if (c == 18) {
                    bw.put(tokExtra[k], 7);
                }
            }
        }
    }

    /**
     * Huffman code lengths limited to {@code maxBits}. Rare symbols are given a minimum count
     * that doubles until the tree fits, which keeps the tree complete (Kraft sum of exactly 1).
     */
    static int[] buildLengths(int[] freq, int maxBits) {
        int n = freq.length;
        int[] lengths = new int[n];
        int m = 0;
        int last = -1;
        for (int s = 0; s < n; s++) {
            if (freq[s] > 0) {
                m++;
                last = s;
            }
        }
        if (m == 0) {
            return lengths;
        }
        if (m == 1) {
            lengths[last] = 1;
            return lengths;
        }
        int[] symbols = new int[m];
        for (int s = 0, k = 0; s < n; s++) {
            if (freq[s] > 0) {
                symbols[k++] = s;
            }
        }
        long[] weight = new long[2 * m - 1];
        int[] parent = new int[2 * m - 1];
        int[] depth = new int[2 * m - 1];
        long[] keys = new long[m];
        for (long countMin = 1; ; countMin <<= 1) {
            for (int k = 0; k < m; k++) {
                long wgt = Math.max(freq[symbols[k]], countMin);
                weight[k] = wgt;
                keys[k] = (wgt << 16) | k;
            }
            Arrays.sort(keys);
            int leaf = 0;
            int inner = m;
            int next = m;
            for (int step = 0; step < m - 1; step++) {
                int a;
                if (leaf < m && (inner >= next || weight[(int) (keys[leaf] & 0xffff)] <= weight[inner])) {
                    a = (int) (keys[leaf++] & 0xffff);
                } else {
                    a = inner++;
                }
                int b;
                if (leaf < m && (inner >= next || weight[(int) (keys[leaf] & 0xffff)] <= weight[inner])) {
                    b = (int) (keys[leaf++] & 0xffff);
                } else {
                    b = inner++;
                }
                weight[next] = weight[a] + weight[b];
                parent[a] = next;
                parent[b] = next;
                next++;
            }
            int root = 2 * m - 2;
            depth[root] = 0;
            int maxDepth = 0;
            for (int node = root - 1; node >= 0; node--) {
                depth[node] = depth[parent[node]] + 1;
                if (node < m && depth[node] > maxDepth) {
                    maxDepth = depth[node];
                }
            }
            if (maxDepth <= maxBits) {
                for (int k = 0; k < m; k++) {
                    lengths[symbols[k]] = depth[k];
                }
                return lengths;
            }
        }
    }

    /** Canonical codes, bit-reversed because VP8L reads bits least-significant first. */
    static int[] canonicalCodes(int[] lengths, int maxBits) {
        int[] blCount = new int[maxBits + 1];
        for (int l : lengths) {
            if (l > 0) {
                blCount[l]++;
            }
        }
        int[] nextCode = new int[maxBits + 2];
        int code = 0;
        for (int bits = 1; bits <= maxBits; bits++) {
            code = (code + blCount[bits - 1]) << 1;
            nextCode[bits] = code;
        }
        int[] codes = new int[lengths.length];
        for (int s = 0; s < lengths.length; s++) {
            int l = lengths[s];
            if (l > 0) {
                codes[s] = Integer.reverse(nextCode[l]++) >>> (32 - l);
            }
        }
        return codes;
    }

    // ------------------------------------------------------------------ output

    private static double log2(double v) {
        return Math.log(v) * 1.4426950408889634;
    }

    private static byte[] wrapRiff(byte[] vp8l) {
        int pad = vp8l.length & 1;
        int riffSize = 4 + 8 + vp8l.length + pad;
        byte[] out = new byte[8 + riffSize];
        int o = 0;
        o = putTag(out, o, "RIFF");
        o = putLE32(out, o, riffSize);
        o = putTag(out, o, "WEBP");
        o = putTag(out, o, "VP8L");
        o = putLE32(out, o, vp8l.length);
        System.arraycopy(vp8l, 0, out, o, vp8l.length);
        return out;
    }

    private static int putTag(byte[] out, int o, String tag) {
        for (int k = 0; k < 4; k++) {
            out[o + k] = (byte) tag.charAt(k);
        }
        return o + 4;
    }

    private static int putLE32(byte[] out, int o, int v) {
        out[o] = (byte) v;
        out[o + 1] = (byte) (v >>> 8);
        out[o + 2] = (byte) (v >>> 16);
        out[o + 3] = (byte) (v >>> 24);
        return o + 4;
    }

    /** Least-significant-bit-first bit writer. */
    private static final class BitWriter {
        private byte[] buf;
        private int pos;
        private long acc;
        private int nbits;

        BitWriter(int capacity) {
            buf = new byte[capacity];
        }

        void put(int bits, int n) {
            acc |= ((long) bits & ((1L << n) - 1)) << nbits;
            nbits += n;
            while (nbits >= 8) {
                if (pos == buf.length) {
                    buf = Arrays.copyOf(buf, buf.length * 2);
                }
                buf[pos++] = (byte) acc;
                acc >>>= 8;
                nbits -= 8;
            }
        }

        byte[] toByteArray() {
            byte[] out = Arrays.copyOf(buf, pos + (nbits > 0 ? 1 : 0));
            if (nbits > 0) {
                out[pos] = (byte) acc;
            }
            return out;
        }
    }
}
