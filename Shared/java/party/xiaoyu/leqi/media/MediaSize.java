package party.xiaoyu.leqi.media;

import java.util.Locale;

public final class MediaSize {
  private MediaSize() {}

  public static String display(long bytes) {
    if (bytes == 0) return "0 M";
    double m = bytes / 1048576.0;
    return m < 0.01 ? "<0.01 M" : String.format(Locale.ROOT, "%.2f M", m);
  }
}
