package party.xiaoyu.leqi;

import android.graphics.Bitmap;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;

/** Composite horizontal sweeps without averaging details at different depths. */
final class StripPanorama {
  private final int width, height;
  private final int[] pixels;
  private int end;
  private static final int STEP = 4;

  StripPanorama(int width, int height) {
    this.width = width;
    this.height = height;
    pixels = new int[width * height];
  }

  void append(Bitmap input, int x, int y) {
    int w = input.getWidth(), h = input.getHeight();
    int[] source = new int[w * h];
    input.getPixels(source, 0, w, 0, 0, w, h);
    int right = Math.min(width, x + w);
    int overlap = Math.min(end, right) - x;
    int[] seam = overlap >= 20 ? findSeam(source, w, h, x, y, overlap) : null;
    float[] shift = seam == null ? null : edgeOffsets(source, w, h, x, y, seam);
    int blend = Math.min(96, overlap / 5);
    for (int row = Math.max(0, y); row < Math.min(height, y + h); row++) {
      int cut = seam == null ? x : seam[row];
      int limit = seam == null ? x : Math.min(end, cut + 2 * blend);
      int sy = row - y;
      for (int u = Math.max(x, cut - blend); u < limit; u++) {
        int dx = u - cut;
        float strength = 1 - smooth(Math.max(0, dx) / (float) (2 * blend));
        int srcX = u - x;
        float sampleY = Math.max(0, Math.min(h - 1, sy + strength * shift[row]));
        int low = (int) sampleY, high = Math.min(h - 1, low + 1);
        int incoming = lerp(source[low * w + srcX], source[high * w + srcX], sampleY - low);
        int idx = row * width + u;
        int existing = pixels[idx];
        // Feather only similar tones. Conflicting high-contrast contours retain
        // the original seam decision rather than becoming two translucent edges.
        float toneAgreement = 1 - smooth((maxDifference(existing, incoming) - 15) / 30f);
        int adj = Math.min(w - 1, srcX + 2);
        int texture = maxDifference(incoming, source[low * w + adj]);
        texture =
            Math.max(texture, maxDifference(incoming, source[Math.min(h - 1, low + 2) * w + srcX]));
        texture =
            Math.max(
                texture, maxDifference(existing, pixels[row * width + Math.min(end - 1, u + 2)]));
        toneAgreement *= 1 - smooth((texture - 3) / 9f);
        float feather = smooth((dx + blend) / (2f * blend));
        float mix = toneAgreement * feather + (1 - toneAgreement) * (dx >= 0 ? 1 : 0);
        pixels[idx] = lerp(existing, incoming, mix);
      }
      int start = Math.max(0, limit);
      if (start < right)
        System.arraycopy(source, sy * w + start - x, pixels, row * width + start, right - start);
    }
    end = Math.max(end, right);
  }

  private static float smooth(float value) {
    float t = Math.max(0, Math.min(1, value));
    return t * t * (3 - 2 * t);
  }

  private static int maxDifference(int a, int b) {
    return Math.max(
        Math.abs((a & 255) - (b & 255)),
        Math.max(
            Math.abs((a >> 8 & 255) - (b >> 8 & 255)),
            Math.abs((a >> 16 & 255) - (b >> 16 & 255))));
  }

  private static int lerp(int a, int b, float t) {
    int rgb = 0xff000000;
    for (int shift = 0; shift <= 16; shift += 8) {
      int v = (a >> shift) & 255;
      rgb |= Math.round(v + t * ((b >> shift & 255) - v)) << shift;
    }
    return rgb;
  }

  private static int luma(int p) {
    return (77 * (p >> 16 & 255) + 150 * (p >> 8 & 255) + 29 * (p & 255)) >> 8;
  }

  /**
   * Fit only the vertical offset of continuous, near-horizontal contours. Use signed luminance
   * gradients so an exposure change cannot move an edge.
   */
  private float[] edgeOffsets(int[] src, int w, int h, int x, int y, int[] seam) {
    float[] shifts = new float[height], confidence = new float[height];
    final int radius = 12;
    for (int row = radius + 10; row < height - radius - 10; row += 2) {
      int center = seam[row], sy = row - y;
      if (sy < radius + 10 || sy >= h - radius - 10 || center - x < 10 || center - x >= w - 10)
        continue;
      double[] costs = new double[2 * radius + 1];
      double energy = 0, across = 0;
      for (int dy = -6; dy <= 6; dy += 2)
        for (int dx = -8; dx <= 8; dx += 2) {
          int a = (row + dy) * width + center + dx, b = (sy + dy) * w + center + dx - x;
          int gy = luma(pixels[a + width]) - luma(pixels[a - width]);
          int gx = luma(pixels[a + 1]) - luma(pixels[a - 1]);
          energy += gy * gy;
          across += gx * gx;
          for (int k = -radius; k <= radius; k++) {
            int i = b + k * w;
            int d = gy - luma(src[i + w]) + luma(src[i - w]);
            costs[k + radius] += d * d;
          }
        }
      if (energy < 2200 || energy < across * 3) continue;
      int best = radius;
      for (int k = 0; k < costs.length; k++) if (costs[k] < costs[best]) best = k;
      if (best == 0 || best == 2 * radius || costs[best] > .55 * energy) continue;
      shifts[row] = best - radius;
      confidence[row] = (float) Math.min(10, energy / 2200);
    }
    float[] result = new float[height];
    for (int row = 0; row < height; row++) {
      float sum = 0, weights = 0;
      for (int k = Math.max(0, row - 18); k <= Math.min(height - 1, row + 18); k++) {
        float weight = (1 - Math.abs(k - row) / 19f) * confidence[k];
        sum += weight * shifts[k];
        weights += weight;
      }
      result[row] = sum / Math.max(4, weights);
    }
    return result;
  }

  private int[] findSeam(int[] src, int w, int h, int x, int y, int overlap) {
    // Avoid the lens edges and leave adjacent seams in chronological order.
    int mid = x + overlap / 2;
    int radius = Math.max(STEP, Math.min(overlap / 3, w / 8));
    int left = mid - radius;
    int cols = 1 + 2 * radius / STEP;
    int rows = (height + STEP - 1) / STEP;
    float[] prev = new float[cols], curr = new float[cols];
    byte[] parent = new byte[rows * cols];
    for (int r = 0; r < rows; r++) {
      int v = Math.min(height - 1, r * STEP);
      int sy = Math.max(0, Math.min(h - 1, v - y));
      for (int c = 0; c < cols; c++) {
        int u = left + c * STEP;
        int dest = v * width + u, i = sy * w + u - x;
        float cost = difference(src[i], pixels[dest]);
        // Prefer joining on smooth surfaces over cutting a sharp contour.
        cost +=
            .30f * (difference(src[i], src[i + 1]) + difference(pixels[dest], pixels[dest + 1]));
        cost += 8f * Math.abs(u - mid) / radius;
        int best = c;
        if (c > 0 && prev[c - 1] + 1 < prev[best]) best = c - 1;
        if (c + 1 < cols && prev[c + 1] + 1 < prev[best]) best = c + 1;
        curr[c] = cost + prev[best] + (best == c ? 0 : 1);
        parent[r * cols + c] = (byte) (best - c);
      }
      float[] swap = prev;
      prev = curr;
      curr = swap;
    }
    int c = 0;
    for (int j = 1; j < cols; j++) if (prev[j] < prev[c]) c = j;
    int[] seam = new int[height];
    for (int r = rows - 1; r >= 0; r--) {
      int u = left + c * STEP;
      Arrays.fill(seam, r * STEP, Math.min(height, (r + 1) * STEP), u);
      c += parent[r * cols + c];
    }
    return seam;
  }

  private static int difference(int a, int b) {
    return Math.abs((a & 255) - (b & 255))
        + Math.abs(((a >> 8) & 255) - ((b >> 8) & 255))
        + Math.abs(((a >> 16) & 255) - ((b >> 16) & 255));
  }

  byte[] jpeg() throws IOException {
    Bitmap output = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
    try {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      if (!output.compress(Bitmap.CompressFormat.JPEG, 94, bytes)) throw new IOException("全景编码失败");
      return bytes.toByteArray();
    } finally {
      output.recycle();
    }
  }
}
