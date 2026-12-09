package party.xiaoyu.leqi.media;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

public final class ViewfinderRoute {
  private ViewfinderRoute() {}

  public static final String CHECK = "VF_PATH:", JOIN = "VF_JOIN:", RELEASE = "VF_RELEASE:", STATE = "VF_STATE:";

  public static String encode(String text) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }

  public static String decode(String encoded) {
    return new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
  }
}
