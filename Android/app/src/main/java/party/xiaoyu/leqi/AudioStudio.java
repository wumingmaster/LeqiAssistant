package party.xiaoyu.leqi;

import android.Manifest;
import android.app.Activity;
import android.content.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import okhttp3.*;
import okio.ByteString;
import org.json.JSONObject;

public final class AudioStudio extends Activity {
  private LinearLayout box;
  private TextView status, lyrics;
  private EditText room;
  private SeekBar timeline;
  private ProgressBar level;
  private TextView route;
  private int lyricsOffsetMs;
  private volatile int microphonePercent;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final TreeMap<Integer, String> words = new TreeMap<>();
  private MediaPlayer player;
  private float backing = .8f;
  private volatile float voice = .4f, threshold = 100;
  private volatile boolean reverb, held;
  private volatile long calibrateUntil;
  private AudioRecord mic;
  private AudioTrack monitor, speaker;
  private volatile int generation;
  private int peers;
  private String floor = "idle";
  private boolean joined, intercom;
  private OkHttpClient client;
  private WebSocket socket;
  private String permissionAction = "";
  private final ExecutorService playback = Executors.newSingleThreadExecutor();
  private final Runnable tick =
      new Runnable() {
        public void run() {
          if (player != null) {
            int ms = player.getCurrentPosition();
            timeline.setProgress(ms);
            Map.Entry<Integer, String> line = words.floorEntry(ms + lyricsOffsetMs);
            lyrics.setText(line == null ? "" : line.getValue());
          }
          if (level != null) {
            level.setProgress(microphonePercent);
            AudioDeviceInfo in = mic == null ? null : mic.getRoutedDevice();
            AudioDeviceInfo out = monitor == null ? null : monitor.getRoutedDevice();
            if (out == null && player != null && android.os.Build.VERSION.SDK_INT >= 28)
              out = player.getRoutedDevice();
            route.setText(
                "输出："
                    + (out == null ? "系统默认" : out.getProductName())
                    + "  ·  麦克风："
                    + (in == null ? "待使用" : in.getProductName()));
          }
          main.postDelayed(this, 200);
        }
      };

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    intercom = "眼镜对讲机".equals(getIntent().getStringExtra("mode"));
    ScrollView scroll = new ScrollView(this);
    box = new LinearLayout(this);
    box.setOrientation(1);
    box.setPadding(24, 40, 24, 30);
    scroll.addView(box);
    setContentView(scroll);
    TextView title = new TextView(this);
    title.setTextSize(24);
    title.setText(intercom ? "眼镜对讲机" : "本地练唱");
    box.addView(title);
    status = new TextView(this);
    box.addView(status);
    if (intercom) roomUi();
    else musicUi();
  }

  private Button button(String s, Runnable action) {
    Button b = new Button(this);
    b.setText(s);
    box.addView(b);
    b.setOnClickListener(v -> action.run());
    return b;
  }

  private void musicUi() {
    lyrics = new TextView(this);
    lyrics.setTextSize(22);
    box.addView(lyrics);
    timeline = new SeekBar(this);
    box.addView(timeline);
    listen(
        timeline,
        value -> {
          if (player != null) player.seekTo(value);
        });
    button(
        "播放 / 暂停伴奏",
        () -> {
          if (player != null) {
            if (player.isPlaying()) player.pause();
            else player.start();
          }
        });
    button("导入伴奏", () -> pick("audio/*", 1));
    button("导入 LRC 歌词", () -> pick("*/*", 2));
    button(
        "恢复内置练唱",
        () -> {
          getPreferences(0).edit().remove("track").remove("lyrics").apply();
          loadMusic();
        });
    button(
        "开启 / 关闭人声返听",
        () -> {
          if (mic != null) {
            stopMic();
            status.setText("返听已关闭");
          } else askMic("monitor");
        });
    button(
        "校准伴奏串音",
        () -> {
          if (mic == null || player == null || !player.isPlaying()) {
            status.setText("请先播放伴奏并开启返听");
            return;
          }
          threshold = 50;
          calibrateUntil = SystemClock.elapsedRealtime() + 1800;
          status.setText("保持安静，正在测量伴奏串音…");
        });
    CheckBox echo = new CheckBox(this);
    echo.setText("人声混响");
    box.addView(echo);
    echo.setOnCheckedChangeListener((v, on) -> reverb = on);
    slider(
        "伴奏音量",
        80,
        v -> {
          backing = v / 100f;
          if (player != null) player.setVolume(backing, backing);
        });
    int db = getPreferences(0).getInt("voice_db", -8);
    voice = (float) Math.pow(10, db / 20.0);
    TextView gain = new TextView(this);
    box.addView(gain);
    gain.setText("人声音量 " + db + " dB");
    SeekBar gainBar = new SeekBar(this);
    gainBar.setMax(42);
    gainBar.setProgress(db + 24);
    box.addView(gainBar);
    listen(
        gainBar,
        v -> {
          int value = v - 24;
          voice = (float) Math.pow(10, value / 20.0);
          gain.setText("人声音量 " + value + " dB");
          getPreferences(0).edit().putInt("voice_db", value).apply();
        });
    lyricsOffsetMs = getPreferences(0).getInt("offset", 0);
    TextView offset = new TextView(this);
    box.addView(offset);
    offset.setText("歌词偏移 " + lyricsOffsetMs + " ms");
    SeekBar offsetBar = new SeekBar(this);
    offsetBar.setMax(40);
    offsetBar.setProgress(20 + lyricsOffsetMs / 100);
    box.addView(offsetBar);
    listen(
        offsetBar,
        v -> {
          lyricsOffsetMs = (v - 20) * 100;
          offset.setText("歌词偏移 " + lyricsOffsetMs + " ms");
          getPreferences(0).edit().putInt("offset", lyricsOffsetMs).apply();
        });
    route = new TextView(this);
    box.addView(route);
    level = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
    level.setContentDescription("麦克风电平");
    box.addView(level);
    loadMusic();
    main.post(tick);
  }

  interface Change {
    void set(int value);
  }

  private void slider(String name, int value, Change changed) {
    TextView label = new TextView(this);
    label.setText(name);
    box.addView(label);
    SeekBar b = new SeekBar(this);
    b.setProgress(value);
    box.addView(b);
    listen(b, changed);
  }

  private void listen(SeekBar b, Change change) {
    b.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          public void onStartTrackingTouch(SeekBar s) {}

          public void onStopTrackingTouch(SeekBar s) {}

          public void onProgressChanged(SeekBar s, int n, boolean user) {
            if (user) change.set(n);
          }
        });
  }

  private void pick(String mime, int code) {
    startActivityForResult(
        new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime),
        code);
  }

  @Override
  protected void onActivityResult(int r, int c, Intent d) {
    super.onActivityResult(r, c, d);
    if (c != RESULT_OK || d == null || d.getData() == null) return;
    Uri uri = d.getData();
    try {
      getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
    } catch (SecurityException ignored) {
    }
    getPreferences(0).edit().putString(r == 1 ? "track" : "lyrics", uri.toString()).apply();
    loadMusic();
  }

  private void loadMusic() {
    if (player != null) {
      player.release();
      player = null;
    }
    words.clear();
    String track = getPreferences(0).getString("track", null),
        lrc = getPreferences(0).getString("lyrics", null);
    try {
      player =
          track == null
              ? MediaPlayer.create(this, R.raw.leqi_practice)
              : MediaPlayer.create(this, Uri.parse(track));
      if (player == null) throw new IOException();
      player.setVolume(backing, backing);
      timeline.setMax(player.getDuration());
      try (InputStream in =
              lrc == null
                  ? getResources().openRawResource(R.raw.leqi_lyrics)
                  : getContentResolver().openInputStream(Uri.parse(lrc));
          BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
        Pattern tag = Pattern.compile("\\[(\\d+):(\\d+(?:[.:]\\d+)?)\\]");
        String line;
        while ((line = reader.readLine()) != null) {
          Matcher tags = tag.matcher(line);
          String body = tags.replaceAll("").trim();
          tags.reset();
          while (tags.find())
            words.put(
                (int)
                    ((Integer.parseInt(tags.group(1)) * 60
                            + Double.parseDouble(tags.group(2).replace(':', '.')))
                        * 1000),
                body);
        }
      }
      status.setText("伴奏已就绪");
    } catch (Exception e) {
      status.setText("无法读取伴奏或歌词，请重新选择");
    }
  }

  private void roomUi() {
    room = new EditText(this);
    room.setSingleLine();
    room.setHint("粘贴 iOS 或眼镜使用的房间邀请链接");
    box.addView(room);
    button(
        "加入 / 退出房间",
        () -> {
          if (socket != null) leave("已退出房间");
          else join();
        });
    Button talk = button("按住讲话", () -> {});
    talk.setOnTouchListener(
        (v, e) -> {
          if (e.getAction() == MotionEvent.ACTION_DOWN) press();
          else if (e.getAction() == MotionEvent.ACTION_UP
              || e.getAction() == MotionEvent.ACTION_CANCEL) releaseFloor();
          return true;
        });
    button(
        "轻点讲话 / 结束",
        () -> {
          if (held) releaseFloor();
          else press();
        });
    client =
        new OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .build();
  }

  private void join() {
    try {
      java.net.URI uri = new java.net.URI(room.getText().toString().trim());
      String id = uri.getFragment();
      if (!"wss".equals(uri.getScheme())
          || uri.getHost() == null
          || uri.getUserInfo() != null
          || uri.getQuery() != null
          || !"/intercom".equals(uri.getPath())
          || id == null
          || !id.matches("[a-f0-9]{32}")) throw new IOException();
      String url =
          new java.net.URI("https", null, uri.getHost(), uri.getPort(), "/intercom", null, null)
              .toASCIIString();
      status.setText("正在加入房间…");
      socket =
          client.newWebSocket(
              new Request.Builder().url(url).build(),
              new WebSocketListener() {
                public void onOpen(WebSocket ws, Response r) {
                  ws.send("{\"type\":\"join\",\"room\":\"" + id + "\"}");
                }

                public void onMessage(WebSocket ws, String text) {
                  main.post(
                      () -> {
                        if (ws != socket) return;
                        try {
                          JSONObject o = new JSONObject(text);
                          String type = o.optString("type");
                          if (type.equals("state")) {
                            joined = true;
                            floor = o.getString("floor");
                            peers = o.getInt("peers");
                            if (floor.equals("self") && held) {
                              if (mic == null) startMic(false);
                            } else {
                              if (floor.equals("self")) signal("release");
                              stopMic();
                            }
                            status.setText(
                                floor.equals("self")
                                    ? "正在讲话"
                                    : floor.equals("other") ? "对方正在讲话" : "房间内 " + peers + " 台设备");
                          } else if (type.equals("busy") || type.equals("alone")) {
                            held = false;
                            stopMic();
                            status.setText(type.equals("busy") ? "对方正在讲话" : "等待另一台设备加入");
                          }
                        } catch (Exception ex) {
                          status.setText("无法处理房间回应");
                        }
                      });
                }

                public void onMessage(WebSocket ws, ByteString bytes) {
                  main.post(
                      () -> {
                        if (ws == socket
                            && floor.equals("other")
                            && bytes.size() > 0
                            && bytes.size() <= 64000) play(bytes.toByteArray());
                      });
                }

                public void onFailure(WebSocket ws, Throwable e, Response r) {
                  main.post(
                      () -> {
                        if (ws == socket) leave("连接失败，请检查房间链接和网络");
                      });
                }

                public void onClosed(WebSocket ws, int code, String reason) {
                  main.post(
                      () -> {
                        if (ws == socket) leave("房间已断开");
                      });
                }
              });
    } catch (Exception e) {
      status.setText("房间链接无效");
    }
  }

  private void press() {
    if (!joined || peers < 2 || floor.equals("other")) {
      status.setText("请等待对方加入并结束发言");
      return;
    }
    held = true;
    askMic("talk");
  }

  private void askMic(String reason) {
    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != 0) {
      permissionAction = reason;
      requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, 93);
      return;
    }
    if (reason.equals("talk")) {
      if (held) signal("take");
    } else startMic(true);
  }

  @Override
  public void onRequestPermissionsResult(int r, String[] p, int[] g) {
    super.onRequestPermissionsResult(r, p, g);
    if (r == 93 && g.length > 0 && g[0] == 0) askMic(permissionAction);
    else {
      held = false;
      status.setText("使用麦克风需要授权");
    }
  }

  private void signal(String type) {
    if (socket != null) socket.send("{\"type\":\"" + type + "\"}");
  }

  private void releaseFloor() {
    if (held) {
      held = false;
      stopMic();
      signal("release");
    }
  }

  private AudioTrack track() {
    int min =
        AudioTrack.getMinBufferSize(
            16000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
    return new AudioTrack(
        AudioManager.STREAM_MUSIC,
        16000,
        AudioFormat.CHANNEL_OUT_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        Math.max(3200, min * 2),
        AudioTrack.MODE_STREAM);
  }

  private void play(byte[] data) {
    try {
      if (speaker == null) {
        speaker = track();
        speaker.play();
      }
      AudioTrack out = speaker;
      playback.execute(
          () -> {
            try {
              out.write(data, 0, data.length);
            } catch (RuntimeException ignored) {
            }
          });
    } catch (RuntimeException e) {
      status.setText("无法播放对方语音");
    }
  }

  private void startMic(boolean listen) {
    if (mic != null) return;
    int epoch = ++generation;
    try {
      int min =
          AudioRecord.getMinBufferSize(
              16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
      AudioRecord input =
          new AudioRecord(
              MediaRecorder.AudioSource.VOICE_COMMUNICATION,
              16000,
              AudioFormat.CHANNEL_IN_MONO,
              AudioFormat.ENCODING_PCM_16BIT,
              Math.max(min * 2, 3200));
      mic = input;
      AudioTrack output = listen ? track() : null;
      monitor = output;
      if (output != null) output.play();
      input.startRecording();
      WebSocket channel = socket;
      status.setText(listen ? "返听已开启" : "正在讲话");
      new Thread(
              () -> {
                short[] samples = new short[320], delay = new short[1280];
                int pos = 0;
                float gate = 0, loudSeconds = 0;
                try {
                  while (epoch == generation) {
                    int n = input.read(samples, 0, samples.length);
                    if (n <= 0) break;
                    if (!listen) {
                      byte[] bytes = new byte[n * 2];
                      for (int i = 0; i < n; i++) {
                        bytes[2 * i] = (byte) samples[i];
                        bytes[2 * i + 1] = (byte) (samples[i] >> 8);
                      }
                      if (channel != null && channel.queueSize() < 64000)
                        channel.send(ByteString.of(bytes));
                      continue;
                    }
                    double sum = 0;
                    int peak = 0;
                    for (int i = 0; i < n; i++) {
                      sum += (double) samples[i] * samples[i];
                      peak = Math.max(peak, Math.abs((int) samples[i]));
                    }
                    float rms = (float) Math.sqrt(sum / n);
                    microphonePercent = Math.min(100, (int) (rms * 100 / 6000));
                    AudioDeviceInfo currentOutput =
                        output == null ? null : output.getRoutedDevice();
                    boolean speakerRoute =
                        currentOutput == null
                            || currentOutput.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
                    boolean loud = rms >= 8192 || (rms >= 1966 && peak <= 2.4f * rms);
                    loudSeconds =
                        speakerRoute && loud
                            ? loudSeconds + n / 16000f
                            : Math.max(0, loudSeconds - 2 * n / 16000f);
                    if (loudSeconds >= .65f) {
                      main.post(
                          () -> {
                            if (epoch == generation) {
                              stopMic();
                              status.setText("检测到持续高音量，返听已暂停");
                            }
                          });
                      break;
                    }
                    long until = calibrateUntil;
                    if (until > 0) {
                      if (SystemClock.elapsedRealtime() < until)
                        threshold = Math.max(threshold, rms * 1.8f);
                      else {
                        calibrateUntil = 0;
                        main.post(() -> status.setText("串音校准完成"));
                      }
                    }
                    float target = until == 0 && rms > threshold ? 1 : 0;
                    gate += .3f * (target - gate);
                    for (int i = 0; i < n; i++) {
                      float dry = samples[i] * voice * gate;
                      float wet = reverb ? delay[pos] * .24f : 0;
                      short mixed = (short) (28000 * Math.tanh((dry + wet) / 28000));
                      delay[pos] = mixed;
                      pos = (pos + 1) % delay.length;
                      samples[i] = mixed;
                    }
                    if (output != null) output.write(samples, 0, n);
                  }
                } catch (RuntimeException ignored) {
                } finally {
                  main.post(
                      () -> {
                        if (mic == input) {
                          stopMic();
                          if (!listen && held) releaseFloor();
                          status.setText("麦克风已停止");
                        }
                        input.release();
                        if (output != null) output.release();
                      });
                }
              },
              "leqi-microphone")
          .start();
    } catch (RuntimeException e) {
      AudioRecord input = mic;
      AudioTrack output = monitor;
      stopMic();
      if (input != null) input.release();
      if (output != null) output.release();
      releaseFloor();
      status.setText("无法启动麦克风");
    }
  }

  private void stopMic() {
    generation++;
    microphonePercent = 0;
    AudioRecord in = mic;
    mic = null;
    if (in != null)
      try {
        in.stop();
      } catch (RuntimeException ignored) {
      }
    AudioTrack out = monitor;
    monitor = null;
    if (out != null)
      try {
        out.pause();
        out.flush();
      } catch (RuntimeException ignored) {
      }
  }

  private void leave(String msg) {
    held = false;
    stopMic();
    joined = false;
    peers = 0;
    floor = "idle";
    if (socket != null) {
      WebSocket old = socket;
      socket = null;
      old.close(1000, "");
    }
    if (speaker != null) {
      AudioTrack out = speaker;
      speaker = null;
      out.pause();
      out.flush();
      playback.execute(out::release);
    }
    status.setText(msg);
  }

  @Override
  protected void onStop() {
    super.onStop();
    if (intercom) leave("已退出房间");
    else {
      stopMic();
      if (player != null && player.isPlaying()) player.pause();
    }
  }

  @Override
  protected void onDestroy() {
    main.removeCallbacksAndMessages(null);
    if (player != null) player.release();
    if (client != null) {
      client.dispatcher().cancelAll();
      client.connectionPool().evictAll();
    }
    playback.shutdown();
    super.onDestroy();
  }
}
