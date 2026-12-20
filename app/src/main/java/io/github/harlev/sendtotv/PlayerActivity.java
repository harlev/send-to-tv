package io.github.harlev.sendtotv;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.ResolvingDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.CaptionStyleCompat;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * Plays the stream the Chrome extension sent ({@link #EXTRA_REQUEST}, see {@link BeamService}), with
 * the page's headers (cookies, referer, user agent) so sites that check them still serve it. Opened
 * from the launcher with nothing to play, it shows how to send a video.
 *
 * Captions: those in the stream itself, plus the ones the page shows beside the video (files, or
 * their text), are on by default when there are any.
 *
 * Remote: OK shows the controls, left / right skip 10 s back / forward, up turns captions on / off,
 * play/pause pauses, BACK stops.
 */
public class PlayerActivity extends Activity {

    static final String EXTRA_REQUEST = "request";
    private static final long SKIP_MS = 10_000;

    private ExoPlayer player;
    private PlayerView view;
    private View idle;
    private TextView idleTitle, idleHint;
    private String title = "", error = "";
    private boolean captionsOn = true;
    /** The caption language wanted for this video, and the language picked for it automatically. */
    private String captionLang, autoLang;
    private boolean captionsPicked;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        BeamService.start(this);
        setTurnScreenOn(true);

        view = new PlayerView(this);
        view.setKeepScreenOn(true);
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS);
        view.setControllerShowTimeoutMs(3_000);
        SubtitleView subtitles = view.getSubtitleView();
        if (subtitles != null) {
            // Big enough to read from the couch, on a dim box so they show over bright scenes.
            subtitles.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 1.15f);
            // Clear of the progress line along the bottom.
            subtitles.setBottomPaddingFraction(0.1f);
            subtitles.setStyle(new CaptionStyleCompat(Color.WHITE, 0x99000000, Color.TRANSPARENT,
                    CaptionStyleCompat.EDGE_TYPE_NONE, Color.TRANSPARENT, null));
        }
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.addView(view);
        root.addView(idle = idleScreen());
        setContentView(root);

        handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handle(intent);
    }

    private void handle(Intent intent) {
        String json = intent.getStringExtra(EXTRA_REQUEST);
        if (json == null) {
            if (player == null) showIdle("");
            return;
        }
        try {
            play(new JSONObject(json));
        } catch (JSONException e) {
            showIdle(e.getMessage());
        }
    }

    private void play(JSONObject req) throws JSONException {
        Map<String, String> headers = new HashMap<>();
        JSONObject h = req.optJSONObject("headers");
        String userAgent = null;
        if (h != null) {
            for (Iterator<String> it = h.keys(); it.hasNext(); ) {
                String k = it.next();
                if (k.equalsIgnoreCase("user-agent")) userAgent = h.getString(k);
                else headers.put(k, h.getString(k));
            }
        }
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true);
        if (userAgent != null) http.setUserAgent(userAgent);

        String url = req.getString("url");
        MediaItem.Builder item = new MediaItem.Builder().setUri(Uri.parse(url));
        switch (req.optString("kind")) {
            case "hls": item.setMimeType(MimeTypes.APPLICATION_M3U8); break;
            case "dash": item.setMimeType(MimeTypes.APPLICATION_MPD); break;
        }
        // Caption files get the headers the page sent for them; everything else, the stream's.
        Map<String, Map<String, String>> subtitleHeaders = new HashMap<>();
        // The language showing on the page, else the last one chosen here, else the browser's, else the TV's.
        captionLang = firstOf(addSubtitles(item, req.optJSONArray("subtitles"), subtitleHeaders),
                req.optString("captionLanguage"), getSharedPreferences("beam", MODE_PRIVATE).getString("captionLang", null),
                req.optString("language"), Locale.getDefault().getLanguage());
        captionsPicked = false;
        android.util.Log.i("Beam", "play " + req.optString("kind") + " captionLanguage=" + req.optString("captionLanguage")
                + " language=" + req.optString("language") + " -> " + captionLang + " subtitles=" + describeSubs(req.optJSONArray("subtitles")));
        Uri first = Uri.parse(url);
        ResolvingDataSource.Factory withHeaders = new ResolvingDataSource.Factory(http, spec -> {
            Map<String, String> h2 = subtitleHeaders.get(spec.uri.toString());
            if (h2 != null) return spec.withAdditionalHeaders(h2);
            return spec.withUri(withQueryOf(first, spec.uri)).withAdditionalHeaders(headers);
        });

        release();
        title = req.optString("title");
        error = "";
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(new DefaultDataSource.Factory(this, withHeaders)))
                .build();
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setPreferredTextLanguage(captionLang)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !captionsOn)
                .build());
        player.addListener(new Player.Listener() {
            @Override
            public void onTracksChanged(Tracks tracks) {
                if (!tracks.containsType(C.TRACK_TYPE_TEXT)) return;
                if (!captionsPicked) {
                    captionsPicked = true;
                    if (captionsOn) pickCaptions(tracks);
                } else {
                    rememberChoice(tracks);
                }
            }

            @Override
            public void onPlayerError(PlaybackException e) {
                error = e.getErrorCodeName() + (e.getCause() != null ? " (" + e.getCause().getMessage() + ")" : "");
                showIdle(getString(R.string.error, error));
            }
        });
        view.setPlayer(player);
        player.setMediaItem(item.build(), Math.round(req.optDouble("position", 0) * 1000));
        player.prepare();
        player.play();
        idle.setVisibility(View.GONE);
        view.setVisibility(View.VISIBLE);
    }

    /**
     * A request to the stream's own server, with the parameters of the first address it lacks. Some
     * sites put an access token there that their web player adds to every playlist and piece it loads;
     * the playlists list those without it, and the server refuses them (403).
     */
    static Uri withQueryOf(Uri first, Uri uri) {
        String host = first.getHost();
        if (first.getQuery() == null || host == null || !host.equalsIgnoreCase(uri.getHost())) return uri;
        Uri.Builder b = uri.buildUpon();
        boolean changed = false;
        for (String name : first.getQueryParameterNames()) {
            if (uri.getQueryParameter(name) != null) continue;
            for (String value : first.getQueryParameters(name)) b.appendQueryParameter(name, value);
            changed = true;
        }
        return changed ? b.build() : uri;
    }

    /**
     * Adds the page's caption tracks to the item. Files are fetched by URL; text the page built itself
     * is written to a file first. Returns the language of the one the page had on (null: any).
     */
    private String addSubtitles(MediaItem.Builder item, JSONArray list, Map<String, Map<String, String>> headers)
            throws JSONException {
        if (list == null) return null;
        List<MediaItem.SubtitleConfiguration> configs = new ArrayList<>();
        String preferred = null;
        for (int i = 0; i < list.length(); i++) {
            JSONObject t = list.getJSONObject(i);
            Uri uri;
            String mime = MimeTypes.TEXT_VTT;
            if (t.has("text")) {
                File f = new File(getCacheDir(), "captions-" + i + ".vtt");
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(t.getString("text").getBytes(StandardCharsets.UTF_8));
                } catch (IOException e) {
                    continue;
                }
                uri = Uri.fromFile(f);
            } else {
                String u = t.optString("url");
                if (u.isEmpty()) continue;
                uri = Uri.parse(u);
                String path = String.valueOf(uri.getPath()).toLowerCase(Locale.ROOT);
                if (path.endsWith(".srt")) mime = MimeTypes.APPLICATION_SUBRIP;
                else if (path.endsWith(".ttml") || path.endsWith(".dfxp") || path.endsWith(".xml")) mime = MimeTypes.APPLICATION_TTML;
                JSONObject h = t.optJSONObject("headers");
                if (h != null) {
                    Map<String, String> m = new HashMap<>();
                    for (Iterator<String> it = h.keys(); it.hasNext(); ) {
                        String k = it.next();
                        // The user agent is set once for every request.
                        if (!k.equalsIgnoreCase("user-agent")) m.put(k, h.getString(k));
                    }
                    headers.put(u, m);
                }
            }
            boolean selected = t.optBoolean("selected");
            String lang = t.optString("lang");
            if (selected && !lang.isEmpty()) preferred = lang;
            configs.add(new MediaItem.SubtitleConfiguration.Builder(uri)
                    .setMimeType(mime)
                    .setLanguage(lang.isEmpty() ? null : lang)
                    .setLabel(t.optString("label").isEmpty() ? null : t.optString("label"))
                    .setSelectionFlags(selected ? C.SELECTION_FLAG_DEFAULT : 0)
                    .build());
        }
        item.setSubtitleConfigurations(configs);
        return preferred;
    }

    /**
     * Shows the caption track in {@link #captionLang}, matching its code or its name ("English",
     * "Inglés"), since sites often label tracks without a proper code. Without one, the stream's
     * default track, else the first.
     */
    private void pickCaptions(Tracks tracks) {
        Tracks.Group match = null, fallback = null;
        for (Tracks.Group g : tracks.getGroups()) {
            if (g.getType() != C.TRACK_TYPE_TEXT) continue;
            androidx.media3.common.Format f = g.getTrackFormat(0);
            boolean isDefault = (f.selectionFlags & C.SELECTION_FLAG_DEFAULT) != 0;
            boolean forced = (f.selectionFlags & C.SELECTION_FLAG_FORCED) != 0;
            if (inLanguage(f, captionLang) && !forced && (match == null || isDefault)) match = g;
            if (fallback == null || isDefault) fallback = g;
        }
        Tracks.Group pick = match != null ? match : fallback;
        if (pick == null) return;
        autoLang = pick.getTrackFormat(0).language;
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setOverrideForType(new TrackSelectionOverride(pick.getMediaTrackGroup(), 0))
                .build());
    }

    /** A language picked with the gear in the controls becomes the one wanted next time. */
    private void rememberChoice(Tracks tracks) {
        for (Tracks.Group g : tracks.getGroups()) {
            if (g.getType() != C.TRACK_TYPE_TEXT || !g.isSelected()) continue;
            String lang = g.getTrackFormat(0).language;
            if (lang != null && !lang.equals(autoLang)) {
                autoLang = captionLang = lang;
                getSharedPreferences("beam", MODE_PRIVATE).edit().putString("captionLang", lang).apply();
            }
            return;
        }
    }

    private static boolean inLanguage(androidx.media3.common.Format f, String lang) {
        if (lang == null || lang.isEmpty()) return false;
        String code = lang.toLowerCase(Locale.ROOT).split("[-_]")[0];
        if (f.language != null && f.language.toLowerCase(Locale.ROOT).split("[-_]")[0].equals(code)) return true;
        if (f.label == null) return false;
        String label = f.label.toLowerCase(Locale.ROOT);
        Locale l = new Locale(code);
        for (Locale in : new Locale[]{Locale.ENGLISH, l, Locale.getDefault()}) {
            String name = l.getDisplayLanguage(in).toLowerCase(Locale.ROOT);
            if (!name.isEmpty() && !name.equals(code) && label.contains(name)) return true;
        }
        return false;
    }

    private static String describeSubs(JSONArray list) {
        if (list == null) return "none";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < list.length(); i++) {
            JSONObject t = list.optJSONObject(i);
            if (t == null) continue;
            b.append("[").append(t.optString("lang")).append("|").append(t.optString("label")).append("|")
                    .append(t.has("text") ? "text" : String.valueOf(Uri.parse(t.optString("url")).getHost()))
                    .append(t.optBoolean("selected") ? "|on" : "").append("]");
        }
        return b.toString();
    }

    private static String firstOf(String... values) {
        for (String v : values) if (v != null && !v.isEmpty()) return v;
        return null;
    }

    void toggleCaptions() {
        if (player == null) return;
        captionsOn = !captionsOn;
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !captionsOn)
                .build());
        if (captionsOn && !hasSelectedCaptions()) pickCaptions(player.getCurrentTracks());
        android.widget.Toast.makeText(this, hasCaptions() ? (captionsOn ? "Captions on" : "Captions off")
                : "No captions for this video", android.widget.Toast.LENGTH_SHORT).show();
    }

    private boolean hasSelectedCaptions() {
        return player.getCurrentTracks().isTypeSelected(C.TRACK_TYPE_TEXT);
    }

    /** Every caption track, for /status: what the stream and page offered and which is on. */
    JSONArray captionTracks() throws JSONException {
        JSONArray out = new JSONArray();
        if (player == null) return out;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_TEXT) continue;
            androidx.media3.common.Format f = g.getTrackFormat(0);
            out.put(new JSONObject().put("label", firstOf(f.label, "")).put("lang", firstOf(f.language, ""))
                    .put("id", firstOf(f.id, "")).put("default", (f.selectionFlags & C.SELECTION_FLAG_DEFAULT) != 0)
                    .put("selected", g.isSelected()));
        }
        return out;
    }

    String wanted() {
        return firstOf(captionLang, "");
    }

    boolean hasCaptions() {
        return player != null && player.getCurrentTracks().containsType(C.TRACK_TYPE_TEXT);
    }

    /** The language of the captions showing, or "". */
    String captionLanguage() {
        if (player == null) return "";
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() == C.TRACK_TYPE_TEXT && g.isSelected()) {
                androidx.media3.common.Format f = g.getTrackFormat(0);
                return firstOf(f.label, f.language, "");
            }
        }
        return "";
    }

        boolean captionsOn() {
        return captionsOn && hasCaptions();
    }

    Player player() {
        return player;
    }

    String title() {
        return title;
    }

    String error() {
        return error;
    }

    // ---- remote ----

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (player == null) return super.dispatchKeyEvent(e);
        int code = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (code == KeyEvent.KEYCODE_BACK) {
            if (!down) {
                if (view.isControllerFullyVisible()) view.hideController();
                else finish();
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_UP && !view.isControllerFullyVisible()) {
            if (down && e.getRepeatCount() == 0) toggleCaptions();
            return true;
        }
        // With the controls hidden, left / right skip right away.
        if (!view.isControllerFullyVisible()
                && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (down) {
                long to = player.getCurrentPosition() + (code == KeyEvent.KEYCODE_DPAD_LEFT ? -SKIP_MS : SKIP_MS);
                player.seekTo(Math.max(0, to));
                view.showController();
            }
            return true;
        }
        return view.dispatchKeyEvent(e) || super.dispatchKeyEvent(e);
    }

    // ---- idle screen ----

    private View idleScreen() {
        float d = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(Color.BLACK);
        box.setPadding(Math.round(120 * d), 0, Math.round(120 * d), 0);
        idleTitle = text(36, 0xFFFFFFFF);
        idleHint = text(18, 0xB3FFFFFF);
        idleHint.setPadding(0, Math.round(16 * d), 0, 0);
        TextView address = text(16, 0x80FFFFFF);
        address.setPadding(0, Math.round(28 * d), 0, 0);
        address.setText("TV address: " + ipAddress() + ":" + BeamService.PORT);
        box.addView(idleTitle);
        box.addView(idleHint);
        box.addView(address);
        return box;
    }

    private TextView text(int sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return t;
    }

    private void showIdle(String problem) {
        idleTitle.setText(problem.isEmpty() ? getString(R.string.idle_title) : problem);
        idleHint.setText(R.string.idle_hint);
        idle.setVisibility(View.VISIBLE);
        view.setVisibility(View.GONE);
    }

    private static String ipAddress() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (!a.isLoopbackAddress() && a instanceof Inet4Address) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return "?";
    }

    // ---- lifecycle ----

    @Override
    protected void onStart() {
        super.onStart();
        Remote.active = this;
    }

    @Override
    protected void onStop() {
        if (Remote.active == this) Remote.active = null;
        // Leaving the player (Home, another app) ends the video, as with casting.
        release();
        finish();
        super.onStop();
    }

    private void release() {
        if (player != null) {
            view.setPlayer(null);
            player.release();
            player = null;
        }
    }
}
