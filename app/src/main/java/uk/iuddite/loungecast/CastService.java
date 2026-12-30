package uk.iuddite.loungecast;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Runs the cast, from screen capture to opening the page on the TV. */
public final class CastService extends Service implements StreamServer.Listener {
    static final String STOP = "stop", RESULT = "result", DATA = "data";
    private static final int[][] QUALITY = { // width, height, fps, bits per second
            {1280, 720, 30, 5_000_000}, {1920, 1080, 30, 9_000_000}, {1920, 1080, 60, 14_000_000}};

    // What the app's screen shows. Written by the service, read on the main thread.
    static volatile boolean active;
    static volatile boolean connected;
    static volatile String status = "";
    static volatile String detail = "";
    static volatile Runnable watcher;
    private static volatile CastService current;

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean stopping;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ScreenPipe screen;
    private SoundPipe sound;
    private StreamServer server;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;
    private String url;
    private volatile Finder.Tv tv;

    @Override public IBinder onBind(Intent i) { return null; }

    static void changeMode(String m) {
        CastService s = current;
        if (s != null && s.server != null) s.server.setMode(m);
    }

    @SuppressWarnings("deprecation") // The typed getParcelableExtra needs Android 13.
    @Override public int onStartCommand(Intent i, int flags, int id) {
        if (i == null || STOP.equals(i.getAction())) {
            end(null);
            return START_NOT_STICKY;
        }
        if (active) {
            // Android insists on this for every foreground start, even a repeated one.
            startForeground(1, notification(status), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            return START_NOT_STICKY;
        }
        active = true;
        connected = false;
        current = this;
        say("Starting", "");
        startForeground(1, notification("Starting"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        Intent data = i.getParcelableExtra(DATA);
        int result = i.getIntExtra(RESULT, Activity.RESULT_CANCELED);
        try {
            begin(result, data);
        } catch (Exception e) {
            Log.e("LoungeCast", "Could not start", e);
            end("Couldn't start casting: " + e.getMessage());
        }
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation") // The dim lock and high-performance Wi-Fi lock have no equivalent for a background cast.
    private void begin(int result, Intent data) throws IOException, InterruptedException {
        String ip = Net.localIp(this);
        if (ip == null) { end("Connect the phone to Wi-Fi first"); return; }
        projection = getSystemService(MediaProjectionManager.class).getMediaProjection(result, data);
        if (projection == null) { end("Android didn't allow screen capture"); return; }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { end(null); }
        }, main);

        wake = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "loungecast:screen");
        wake.acquire(12 * 60 * 60 * 1000L);
        wifi = ((WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE))
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "loungecast:wifi");
        wifi.acquire();

        Prefs prefs = new Prefs(this);
        boolean withSound = prefs.sound()
                && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        server = new StreamServer(prefs.code(), asset("tv.html"), prefs.mode(), withSound, this);
        int port = server.start(8765);
        url = "http://" + ip + ":" + port + "/" + prefs.code();

        int[] q = QUALITY[Math.max(0, Math.min(2, prefs.quality()))];
        long t0 = System.nanoTime();
        screen = new ScreenPipe(q[0], q[1], q[2], q[3], t0, server, why -> main.post(() -> end(why)));
        Surface surface = screen.start();
        if (surface == null) { end("Screen capture failed"); return; }
        // Always a 16:9 landscape canvas. Android fits the phone's screen inside it and handles
        // rotation itself, so turning the phone never interrupts the stream.
        display = projection.createVirtualDisplay("LoungeCast", q[0], q[1], 320,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, main);
        if (withSound) {
            sound = new SoundPipe(projection, t0, server);
            sound.start();
        }
        tv = prefs.tv();
        new Thread(this::openOnTv, "open-tv").start();
    }

    private void openOnTv() {
        Finder.Tv t = tv;
        if (t == null) { askByHand("Open this address in the TV's web browser"); return; }
        Prefs prefs = new Prefs(this);
        try {
            say("Connecting to " + t.name, "");
            LgTv lg;
            try {
                lg = connect(t, prefs);
            } catch (LgTv.Denied e) {
                throw e;
            } catch (IOException e) {
                // The router may have given the TV a new address since last time.
                say("Looking for " + t.name, "");
                Finder.Tv moved = null;
                String ip = Net.localIp(this);
                if (ip != null) for (Finder.Tv f : Finder.find(ip)) if (f.id.equals(t.id)) moved = f;
                if (moved == null || stopping) throw e;
                prefs.setTv(moved);
                tv = t = moved;
                lg = connect(t, prefs);
            }
            try (LgTv l = lg) {
                if (stopping || connected) return;
                say("Opening on " + t.name, "");
                try { l.openBrowser(url); } catch (IOException e) { l.openUrl(url); }
                if (arrived(15)) return;
                l.openUrl(url);
                if (arrived(15)) return;
            }
            askByHand("The TV hasn't opened the page. Type this into its web browser");
        } catch (LgTv.Denied e) {
            askByHand("The TV said no. Cast again and choose Allow, or type this into its web browser");
        } catch (IOException e) {
            Log.w("LoungeCast", "TV not reachable", e);
            askByHand("Can't reach the TV. Check it's on and on this Wi-Fi, or type this into its web browser");
        }
    }

    private LgTv connect(Finder.Tv t, Prefs prefs) throws IOException {
        return LgTv.connect(t.ip, prefs.store(t.id), () -> say("Choose Allow on the TV", "Use the TV's remote. You only do this once."));
    }

    private boolean arrived(int seconds) {
        for (int i = 0; i < seconds * 5 && !stopping; i++) {
            if (connected) return true;
            try { Thread.sleep(200); } catch (InterruptedException e) { return true; }
        }
        return connected || stopping;
    }

    private void askByHand(String why) {
        if (!stopping && !connected) say(why, url.substring(7));
    }

    private byte[] asset(String name) throws IOException {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        }
    }

    // ---- news from the stream ----

    @Override public void onKeyFrameNeeded() { if (screen != null) screen.requestKeyFrame(); }

    @Override public void onCongestion() { if (screen != null) screen.congested(); }

    @Override public void onClients(int count) {
        boolean was = connected;
        connected = count > 0;
        if (connected && !was) say("Casting", "");
        else if (!connected && was) say("TV disconnected. Waiting for it to come back", url.substring(7));
    }

    @Override public void onStats(String mode, int delayMs) {
        if (!connected) return;
        String d = mode.equals("pic") ? "Picture mode" : "Video mode, " + Math.round(delayMs / 100f) / 10f + " s buffered on the TV";
        if (!d.equals(detail)) say("Casting", d);
    }

    private void say(String s, String d) {
        if (stopping) return;
        boolean changed = !s.equals(status);
        status = s;
        detail = d;
        if (changed && active) getSystemService(NotificationManager.class).notify(1, notification(s));
        poke();
    }

    private void poke() {
        main.post(() -> { Runnable w = watcher; if (w != null) w.run(); });
    }

    private Notification notification(String text) {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("cast", "Casting", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, CastService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "cast").setSmallIcon(R.drawable.ic_cast)
                .setContentTitle("LoungeCast").setContentText(text).setContentIntent(open).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop casting", stop).build()).build();
    }

    /** Stops everything. Safe to call more than once; always runs on the main thread. */
    private void end(String why) {
        if (stopping) return;
        stopping = true;
        final Finder.Tv t = tv;
        final boolean closeTv = connected && t != null;
        final Prefs prefs = new Prefs(this);
        final MediaProjection p = projection;
        final VirtualDisplay d = display;
        status = "Stopping";
        detail = "";
        connected = false;
        poke();
        if (wake != null && wake.isHeld()) wake.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        new Thread(() -> {
            if (server != null) server.stop();
            if (sound != null) sound.stop();
            if (d != null) d.release();
            if (screen != null) screen.stop();
            if (p != null) p.stop();
            main.post(() -> {
                active = false;
                status = why == null ? "" : why;
                if (current == this) current = null;
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                poke();
            });
            // Only with a saved pairing, so stopping never puts a question on the TV.
            if (closeTv && prefs.store(t.id).get("key") != null) {
                try (LgTv lg = LgTv.connect(t.ip, prefs.store(t.id), () -> { })) {
                    lg.closeBrowser();
                } catch (IOException ignored) { }
            }
        }, "stop-cast").start();
    }

    @Override public void onDestroy() {
        end(null);
        super.onDestroy();
    }
}
