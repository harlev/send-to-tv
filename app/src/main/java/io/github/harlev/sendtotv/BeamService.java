package io.github.harlev.sendtotv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * A tiny HTTP server on {@link #PORT} for the Chrome extension:
 * <ul>
 *   <li>POST /play {url, kind, headers, title, position} opens the player with that stream.</li>
 *   <li>POST /control {action: toggle | seek | stop, seconds} controls it.</li>
 *   <li>GET /status says what's playing.</li>
 * </ul>
 * It runs as a foreground service so it keeps listening while other apps are on screen.
 */
public class BeamService extends Service {

    static final int PORT = 8765;
    private static final String TAG = "Beam";
    private static final String CHANNEL = "receiver";

    private ServerSocket server;

    static void start(Context context) {
        context.startForegroundService(new Intent(context, BeamService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.channel),
                NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(getString(R.string.listening))
                .build();
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        Thread t = new Thread(this::serve, "beam-server");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void serve() {
        try (ServerSocket s = new ServerSocket(PORT)) {
            server = s;
            while (!s.isClosed()) {
                Socket c = s.accept();
                new Thread(() -> handle(c), "beam-request").start();
            }
        } catch (IOException e) {
            Log.w(TAG, "server stopped", e);
        }
    }

    private void handle(Socket c) {
        try (c) {
            c.setSoTimeout(10_000);
            InputStream in = c.getInputStream();
            String[] start = String.valueOf(readLine(in)).split(" ");
            if (start.length < 2) return;
            int length = 0;
            for (String line; (line = readLine(in)) != null && !line.isEmpty(); ) {
                if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    length = Integer.parseInt(line.substring(15).trim());
                }
            }
            // Content-Length counts bytes, and captions can hold any characters: read bytes, then decode.
            byte[] body = new byte[length];
            for (int read = 0; read < length; ) {
                int n = in.read(body, read, length - read);
                if (n < 0) break;
                read += n;
            }
            String method = start[0], path = start[1];
            if (method.equals("OPTIONS")) {
                reply(c.getOutputStream(), 204, "");
                return;
            }
            JSONObject req = length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
            switch (method + " " + path) {
                case "POST /play":
                    play(req);
                    reply(c.getOutputStream(), 200, "{\"ok\":true}");
                    break;
                case "POST /control":
                    Remote.control(req.optString("action"), req.optDouble("seconds", 0));
                    reply(c.getOutputStream(), 200, Remote.status().toString());
                    break;
                case "GET /status":
                    reply(c.getOutputStream(), 200, Remote.status().toString());
                    break;
                default:
                    reply(c.getOutputStream(), 404, "{\"error\":\"not found\"}");
            }
        } catch (IOException | JSONException | NumberFormatException e) {
            Log.w(TAG, "bad request", e);
        }
    }

    @SuppressWarnings("deprecation") // the only wake lock that still wakes the screen for an app
    private void play(JSONObject req) {
        // Ends the screensaver (or wakes the TV) first: under it, the player would open hidden and stop.
        PowerManager.WakeLock wake = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "beam:play");
        wake.acquire(3000);
        Intent i = new Intent(this, PlayerActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(PlayerActivity.EXTRA_REQUEST, req.toString());
        startActivity(i);
    }

    /** One header line (ASCII), without the line break; null at the end of the stream. */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int b; (b = in.read()) != '\n'; ) {
            if (b < 0) return line.size() == 0 ? null : line.toString("ISO-8859-1");
            if (b != '\r') line.write(b);
        }
        return line.toString("ISO-8859-1");
    }

    private static void reply(OutputStream out, int code, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + (code < 300 ? " OK" : " Error") + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Access-Control-Allow-Private-Network: true\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.flush();
    }
}
