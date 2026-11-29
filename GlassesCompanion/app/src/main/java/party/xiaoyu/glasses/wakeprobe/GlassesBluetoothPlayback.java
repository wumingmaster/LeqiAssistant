package party.xiaoyu.glasses.wakeprobe;

import android.content.ComponentName;
import android.content.Context;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;

import java.util.LinkedHashMap;

final class GlassesBluetoothPlayback {
    static final String PAUSE = "AUDIO_BT_PAUSE:";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final LinkedHashMap<String, String> completed = new LinkedHashMap<>();
    private static Request inFlight;

    static void pause(Context context, String message) {
        String id = message.substring(PAUSE.length());
        if (!id.matches("[a-f0-9]{32}")) return;
        MAIN.post(() -> {
            String previous = completed.get(id);
            if (previous != null) { reply(id, previous); return; }
            if (inFlight != null) {
                if (!inFlight.id.equals(id)) reply(id, "busy");
                return;
            }
            if (context == null) { reply(id, "unavailable"); return; }
            inFlight = new Request(context, id);
            inFlight.connect();
        });
    }

    private static void reply(String id, String state) {
        MainActivity.sendProcessReply("AUDIO_BT_PAUSED:" + id + ":" + state);
    }

    private static final class Request {
        private final Context context;
        final String id;
        private MediaBrowser browser;
        private MediaController controller;
        private boolean pauseSent;
        private final Runnable timeout = () -> finish(pauseSent ? "unconfirmed" : "unavailable");

        private final MediaController.Callback playback = new MediaController.Callback() {
            @Override public void onPlaybackStateChanged(PlaybackState updated) {
                if (!pauseSent || updated == null) return;
                int state = updated.getState();
                if (state == PlaybackState.STATE_PAUSED || state == PlaybackState.STATE_STOPPED) finish("paused");
            }

            @Override public void onSessionDestroyed() { finish("unconfirmed"); }
        };

        Request(Context context, String id) {
            this.context = context;
            this.id = id;
        }

        void connect() {
            try {
                // Bind to the Bluetooth media session so a local player on the glasses
                // cannot receive the pause intended for the current Bluetooth source.
                ComponentName bluetooth = new ComponentName("com.android.bluetooth",
                        "com.android.bluetooth.avrcpcontroller.BluetoothMediaBrowserService");
                browser = new MediaBrowser(context, bluetooth, new MediaBrowser.ConnectionCallback() {
                    @Override public void onConnected() { pausePlayingSource(); }
                    @Override public void onConnectionFailed() { finish("unavailable"); }
                    @Override public void onConnectionSuspended() { finish("unconfirmed"); }
                }, null);
                MAIN.postDelayed(timeout, 3000);
                browser.connect();
            } catch (RuntimeException error) {
                finish("unavailable");
            }
        }

        private void pausePlayingSource() {
            if (inFlight != this) return;
            try {
                controller = new MediaController(context, browser.getSessionToken());
                PlaybackState current = controller.getPlaybackState();
                if (current == null || current.getState() != PlaybackState.STATE_PLAYING) {
                    finish("no_playback");
                    return;
                }
                if ((current.getActions() & PlaybackState.ACTION_PAUSE) == 0) {
                    finish("unavailable");
                    return;
                }
                controller.registerCallback(playback, MAIN);
                pauseSent = true;
                controller.getTransportControls().pause();
            } catch (RuntimeException error) {
                finish("unavailable");
            }
        }

        private void finish(String state) {
            if (inFlight != this) return;
            inFlight = null;
            MAIN.removeCallbacks(timeout);
            if (controller != null) controller.unregisterCallback(playback);
            if (browser != null) browser.disconnect();
            completed.put(id, state);
            if (completed.size() > 16) completed.remove(completed.keySet().iterator().next());
            reply(id, state);
        }
    }
}
