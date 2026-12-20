package io.github.harlev.sendtotv;

import android.os.Handler;
import android.os.Looper;

import androidx.media3.common.Player;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Lets the server thread reach the player, which lives on the main thread. */
final class Remote {

    private static final Handler main = new Handler(Looper.getMainLooper());
    /** The showing player, or null. Only touched on the main thread. */
    static PlayerActivity active;

    private Remote() {
    }

    static void control(String action, double seconds) {
        runOnMain(() -> {
            if (active == null) return;
            if (action.equals("stop")) {
                active.finish();
                return;
            }
            Player p = active.player();
            if (p == null) return;
            switch (action) {
                case "toggle":
                    if (p.isPlaying()) p.pause();
                    else p.play();
                    break;
                case "captions":
                    active.toggleCaptions();
                    break;
                case "seek":
                    p.seekTo(Math.max(0, p.getCurrentPosition() + Math.round(seconds * 1000)));
                    break;
            }
        });
    }

    static JSONObject status() {
        JSONObject o = new JSONObject();
        runOnMain(() -> {
            try {
                Player p = active == null ? null : active.player();
                o.put("active", p != null);
                if (active != null) o.put("error", active.error());
                if (p == null) return;
                o.put("title", active.title());
                o.put("playing", p.isPlaying());
                o.put("position", p.getCurrentPosition() / 1000.0);
                o.put("duration", p.getDuration() < 0 ? 0 : p.getDuration() / 1000.0);
                o.put("hasCaptions", active.hasCaptions());
                o.put("captions", active.captionsOn());
                o.put("captionLanguage", active.captionLanguage());
                o.put("wantedLanguage", active.wanted());
                o.put("captionTracks", active.captionTracks());
            } catch (JSONException ignored) {
            }
        });
        return o;
    }

    /** Runs r on the main thread and waits for it (briefly). */
    private static void runOnMain(Runnable r) {
        CountDownLatch done = new CountDownLatch(1);
        main.post(() -> {
            try {
                r.run();
            } finally {
                done.countDown();
            }
        });
        try {
            done.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
