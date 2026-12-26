package local.glasscam;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The HTTP server, on public Android APIs only.
 *
 * Nothing is captured until a client asks: the camera is open only while a video/still client is connected, the
 * microphone only while an audio client is. Before either opens, the red LIVE text must be on the display (Ui.showLive);
 * if it can't be shown, the capture is refused. It stops on stop(), GET /stop, its timeout, heat, or low battery.
 * Only the addresses in Options.allow may connect, and it writes no files.
 *
 * Endpoints: /video.mjpeg (multipart MJPEG, X-Timestamp = device ms at frame arrival), /snap.jpg
 * (full-size still; ?size=preview for a preview frame), /frame.jpg (the next frame of the running video at the camera's
 * full video size; ?quality=N), /audio.wav (16 kHz mono s16le; ?secs=N for a clip, ?src=voice, ?beep=1), /play?rate=N
 * (plays the 16-bit mono samples that follow the request on the Glass's speaker), /status (JSON), /time, /stop.
 *
 * A Glass that was asleep may still be without Wi-Fi: it waits up to WIFI_MS for it before anything else.
 *
 * Started from the Glass's camera button (Options.callPort set), it calls the listed computers on that port and waits for one
 * to connect; it stops when none answers, and when the computer that did has gone. The call and its answer are one line each:
 *   GLASS 1 <token> start <serial number>   ->   OK
 *   GLASS 1 <token> stop <reason>           ->   OK
 *
 * With hd, the camera runs at 1280x720 and the video is scaled down here to its usual size, so /frame.jpg can give a picture
 * with four times the detail while the video runs. With pattern, neither the camera nor the microphone is used: a moving
 * test picture and a soft tone take their place.
 */
class Streamer {
    static final String TAG = "glasscam";
    static final String VERSION = "1.3";

    interface Ui {
        boolean showLive();         // put liveText() on the display now; false = the screen isn't showing
        void changed();
        boolean showing();
        void stopped(String why);
    }

    static class Options {
        Set<String> allow = new HashSet<String>();
        int port = 8090, timeoutSec = 300, w = 640, h = 360, fps = 15, quality = 60, maxTempC = 60, minBattery = 20;
        int callPort = 0;               // set = started from the camera button: call the computer on this port
        String token = "-";
        boolean hd = false, pattern = false;

        static Options from(Intent i) {
            Options o = new Options();
            String a = i.getStringExtra("allow");
            if (a != null) for (String s : a.split(",")) if (s.trim().length() > 0) o.allow.add(s.trim());
            if (o.allow.isEmpty()) throw new IllegalArgumentException("no computer named in 'allow'");
            o.port = range("port", i.getIntExtra("port", o.port), 1024, 65535);
            o.timeoutSec = range("timeout", i.getIntExtra("timeout", o.timeoutSec), 10, 3600);
            o.fps = range("fps", i.getIntExtra("fps", o.fps), 1, 30);
            o.quality = range("quality", i.getIntExtra("quality", o.quality), 10, 95);
            o.maxTempC = range("maxtemp", i.getIntExtra("maxtemp", o.maxTempC), 20, 60);          // can only be made stricter
            o.minBattery = range("minbattery", i.getIntExtra("minbattery", o.minBattery), 20, 100);
            if (i.hasExtra("call")) o.callPort = range("call", i.getIntExtra("call", 0), 1024, 65535);
            String tk = i.getStringExtra("token");
            if (tk != null) { if (!tk.matches("[0-9A-Za-z]{1,64}")) throw new IllegalArgumentException("bad token"); o.token = tk; }
            o.hd = i.getBooleanExtra("hd", false);
            o.pattern = i.getBooleanExtra("pattern", false);
            String size = i.getStringExtra("size");
            if (size != null) {
                String[] p = size.split("x");
                try { o.w = Integer.parseInt(p[0]); o.h = Integer.parseInt(p[1]); }
                catch (RuntimeException e) { throw new IllegalArgumentException("bad size " + size); }
            }
            return o;
        }
        private static int range(String n, int v, int lo, int hi) {
            if (v < lo || v > hi) throw new IllegalArgumentException(n + " must be " + lo + "-" + hi);
            return v;
        }
    }

    /** A capture that could not start or broke; the text goes to the client (503) and to the display. */
    static class CaptureException extends IOException { CaptureException(String m) { super(m); } }

    private final Context ctx;
    private final Options opt;
    private final Ui ui;
    private final long startMs = SystemClock.elapsedRealtime();
    private final Object lifeLock = new Object();
    private final CountDownLatch stoppedLatch = new CountDownLatch(1);
    private volatile boolean running = true;
    private volatile String stopReason;
    private volatile String lastError;
    private volatile long lastErrorMs;
    private ServerSocket server;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    Streamer(Context ctx, Options opt, Ui ui) { this.ctx = ctx; this.opt = opt; this.ui = ui; }

    private void log(String s) { Log.i(TAG, s); }

    private void error(String s) {
        lastError = s;
        lastErrorMs = SystemClock.elapsedRealtime();
        Log.w(TAG, s);
        ui.changed();
    }
    String recentError() { return lastError != null && SystemClock.elapsedRealtime() - lastErrorMs < 10000 ? lastError : null; }

    int secondsLeft() { return (int) Math.max(0, opt.timeoutSec - (SystemClock.elapsedRealtime() - startMs) / 1000); }

    /** What is in use right now, or null. */
    String liveText() {
        boolean c = camLive, m = micLive;
        if (opt.pattern) return c || m ? "TEST PICTURE" : null;
        return c && m ? "LIVE: camera + microphone" : c ? "LIVE: camera" : m ? "LIVE: microphone" : null;
    }

    /** What the display says while nothing is in use. */
    String idleText() { return waitingForWifi ? "connecting..." : opt.callPort == 0 ? "ready" : answeredBy == null ? "calling..." : "starting..."; }
    /** The small line under it, or null for the usual one. */
    String idleDetail() { return waitingForWifi ? "waiting for Wi-Fi, " + Math.max(0, (WIFI_MS - (SystemClock.elapsedRealtime() - startMs)) / 1000) + " s left" : null; }

    // ------------------------------------------------------------------ health
    private static int readInt(String path) {
        try {
            BufferedReader r = new BufferedReader(new FileReader(path));
            try { return Integer.parseInt(r.readLine().trim()); } finally { r.close(); }
        } catch (Exception e) { return Integer.MIN_VALUE; }
    }
    private static final String TEMP = "/sys/devices/platform/notle_pcb_sensor.0/temperature";
    private static final String GAUGE = "/sys/class/power_supply/bq27520-0", OLD_GAUGE = "/sys/class/power_supply/twl6030_battery";
    private static double tempC() { int v = readInt(TEMP); return v == Integer.MIN_VALUE ? Double.NaN : v / 1000.0; }
    /** Battery current in mA, negative while discharging; 0 if it can't be read. */
    private static int currentMa() {
        int v = readInt(GAUGE + "/current_now");
        if (v == Integer.MIN_VALUE) v = readInt(OLD_GAUGE + "/current_now");
        return v == Integer.MIN_VALUE ? 0 : v / 1000;
    }
    private int battery() {
        Intent b = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null) return -1;
        int l = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), s = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        return l < 0 || s <= 0 ? -1 : l * 100 / s;
    }
    // The Android 4.0.4 unit's twl6030 gauge reads the voltage, which sags under load: there the battery stop uses the level at the
    // start minus the charge drawn since. The bq27520 of the 4.4.4 unit is a real gauge and is used as it is.
    private static final int BATTERY_MAH = 570;
    private final boolean voltageGauge = !new File(GAUGE).exists() && new File(OLD_GAUGE).exists();
    private int batteryAtStart = -1;
    private double usedMah = 0;
    private long lastBatMs = 0;
    private synchronized int batteryEstimate(int gauge) {
        long now = SystemClock.elapsedRealtime();
        int ma = currentMa();
        if (lastBatMs > 0 && ma < 0) usedMah += -ma * (now - lastBatMs) / 3600000.0;
        lastBatMs = now;
        return voltageGauge ? (int) Math.round(batteryAtStart - usedMah / BATTERY_MAH * 100) : gauge;
    }

    // ------------------------------------------------------------------ life
    /** Starts the server. Returns null, or why it can't start. Called on the main thread, does no network work. */
    String start() {
        double t = tempC();
        batteryAtStart = battery();
        if (Double.isNaN(t)) return "can't read the Glass's temperature";
        if (t >= opt.maxTempC) return "too warm: " + t + " C (limit " + opt.maxTempC + ")";
        if (batteryAtStart < opt.minBattery) return "battery at " + batteryAtStart + " % (needs " + opt.minBattery + ")";
        WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        if (!wm.isWifiEnabled()) return "Wi-Fi is switched off on this Glass";
        // full-high-perf turns off the Wi-Fi power saving that otherwise adds seconds of delay. Holding it also makes Android
        // turn the Wi-Fi back on after a sleep, and keeps it on while this runs.
        wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, TAG);
        wifi.setReferenceCounted(false);
        wifi.acquire();
        wake = ((PowerManager) ctx.getSystemService(Context.POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG);
        wake.setReferenceCounted(false);
        wake.acquire((opt.timeoutSec + 15) * 1000L);   // lapses by itself
        final WifiManager w = wm;
        new Thread("server") { public void run() { serve(w); } }.start();
        return null;
    }

    /** Our address, or 0 while the Wi-Fi is not connected (just after a sleep the old address can still be listed). */
    private static int wifiAddress(WifiManager wm) {
        WifiInfo w = wm.getConnectionInfo();
        return w == null || w.getSupplicantState() != SupplicantState.COMPLETED ? 0 : w.getIpAddress();
    }
    private static final int WIFI_MS = 45000;
    private volatile boolean waitingForWifi = false;

    /** Waits for the Wi-Fi that a sleeping Glass had off, and says so on the display. 0 = it did not come in time, or stopped. */
    private int awaitWifi(WifiManager wm) {
        int ip = wifiAddress(wm);
        if (ip != 0) return ip;
        waitingForWifi = true;
        ui.changed();
        while (ip == 0 && running && SystemClock.elapsedRealtime() - startMs < WIFI_MS) { SystemClock.sleep(100); ip = wifiAddress(wm); }
        waitingForWifi = false;
        ui.changed();
        log((ip == 0 ? "no Wi-Fi after " : "Wi-Fi back after ") + (SystemClock.elapsedRealtime() - startMs) + " ms");
        return ip;
    }

    void stop(String why) {
        synchronized (lifeLock) {
            if (stopReason == null) stopReason = why;
            running = false;
            lifeLock.notifyAll();
        }
        ServerSocket ss = server;
        if (ss != null) try { ss.close(); } catch (IOException e) { }
        synchronized (jpegLock) { jpegLock.notifyAll(); }
        synchronized (yuvLock) { yuvLock.notifyAll(); }
    }

    boolean awaitStopped(long ms) {
        try { return stoppedLatch.await(ms, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { return false; }
    }

    private void serve(WifiManager wm) {
        camThread = new HandlerThread("cam");
        camThread.start();
        camHandler = new Handler(camThread.getLooper());
        try {
            int ip = awaitWifi(wm);
            if (ip == 0) { stop("no Wi-Fi: is the Glass at home?"); return; }
            byte[] a = { (byte) ip, (byte) (ip >> 8), (byte) (ip >> 16), (byte) (ip >> 24) };
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByAddress(a), opt.port), 8);
            server.setSoTimeout(1000);
            log("serving on port " + opt.port + " for " + opt.allow.size() + " address(es), " + opt.timeoutSec + " s, " + opt.w + "x"
                    + opt.h + " <=" + opt.fps + " fps q" + opt.quality + ", " + tempC() + " C, battery " + batteryAtStart + " %");
            thread("encoder", new Runnable() { public void run() { encoderLoop(); } });
            thread("watchdog", new Runnable() { public void run() { watchdog(); } });
            if (opt.callPort != 0) thread("call", new Runnable() { public void run() { callStart(); } });
            while (running) {
                final Socket s;
                try { s = server.accept(); } catch (SocketTimeoutException e) { continue; }
                if (!opt.allow.contains(s.getInetAddress().getHostAddress())) { log("refused a connection from another address"); s.close(); continue; }
                thread("client", new Runnable() { public void run() { new Client(s).handle(); } });
            }
        } catch (Throwable t) {
            if (running) { Log.e(TAG, "server", t); stop("server error: " + t.getMessage()); }
        } finally {
            shutdown();
        }
    }

    private static void thread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ calling the computer (button start)
    private volatile String answeredBy;             // the computer that took the call
    private volatile long idleSince = SystemClock.elapsedRealtime();
    private static final int CALL_MS = 20000, CONNECT_MS = 15000, GONE_MS = 4000;

    private boolean call(String ip, String what, int ms) {
        Socket c = new Socket();
        try {
            c.connect(new InetSocketAddress(InetAddress.getByName(ip), opt.callPort), ms);
            c.setSoTimeout(ms);
            c.getOutputStream().write(("GLASS 1 " + opt.token + " " + what.replace('\n', ' ') + "\n").getBytes("UTF-8"));
            return "OK".equals(readLine(c.getInputStream()));
        } catch (IOException e) {
            return false;
        } finally {
            try { c.close(); } catch (IOException e) { }
        }
    }

    private void callStart() {
        long end = SystemClock.elapsedRealtime() + CALL_MS;
        while (running && SystemClock.elapsedRealtime() < end) {
            for (String ip : opt.allow) if (running && call(ip, "start " + Build.SERIAL, 2500)) {
                log("the computer took the call after " + (SystemClock.elapsedRealtime() - startMs) + " ms");
                idleSince = SystemClock.elapsedRealtime();
                answeredBy = ip;
                ui.changed();
                return;
            }
            SystemClock.sleep(300);
        }
        if (running) stop("the computer does not answer");
    }

    /** Started from the button, it lives only as long as the computer uses it. */
    private void checkComputer(long now) {
        if (opt.callPort == 0 || answeredBy == null) return;
        if (videoClients > 0 || audioClientsN > 0) { idleSince = 0; everUsed = true; return; }
        if (idleSince == 0) idleSince = now;
        if (now - idleSince > (everUsed ? GONE_MS : CONNECT_MS)) stop(everUsed ? "the computer closed the view" : "the computer did not connect");
    }
    private boolean everUsed = false;

    private void shutdown() {
        log("stopping: " + stopReason);
        if (server != null) try { server.close(); } catch (IOException e) { }
        synchronized (audioLock) { for (ArrayBlockingQueue<Chunk> q : audioClients) q.offer(END); }
        closeCamera();
        Thread at;
        synchronized (audioLock) { at = audioThread; }
        if (at != null) try { at.join(3000); } catch (InterruptedException e) { }
        camThread.quit();
        if (answeredBy != null) call(answeredBy, "stop " + stopReason, 1500);
        if (wifi != null) wifi.release();
        if (wake != null && wake.isHeld()) wake.release();
        boolean clean = !camLive && !micLive;
        log("stopped: " + stopReason + "; camera " + (camLive ? "ON" : "off") + ", microphone " + (micLive ? "ON" : "off") + ", "
                + framesOut + " frames sent out, " + tempC() + " C, battery " + battery() + " %");
        stoppedLatch.countDown();
        ui.stopped(stopReason);
        if (!clean) {   // a hung camera or microphone call: ending the process is what surely lets go of both
            Log.e(TAG, "camera or microphone did not close; ending the process");
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }

    private void watchdog() {
        long lastLog = 0;
        while (running) {
            long now = SystemClock.elapsedRealtime();
            double t = tempC();
            int gauge = battery(), est = batteryEstimate(gauge);
            if (secondsLeft() <= 0) stop("time is up (" + opt.timeoutSec + " s)");
            else if (Double.isNaN(t)) stop("can't read the temperature");
            else if (t >= opt.maxTempC) stop("too hot: " + t + " C");
            else if (est < opt.minBattery) stop("battery low: " + est + " %");
            else if (gauge < 5) stop("battery gauge reads " + gauge + " %");
            checkComputer(now);
            // a client that stopped reading (its computer went away) must not keep the camera or microphone on
            synchronized (clients) { for (Client c : clients) c.dropIfStuck(now); }
            if (now - lastLog >= 10000) {
                lastLog = now;
                log(t + " C, battery " + gauge + " % (est " + est + "), " + currentMa() + " mA, camera " + camLive + ", mic " + micLive
                        + ", clients " + videoClients + "/" + audioClientsN + ", frames " + framesIn + "/" + framesOut);
            }
            synchronized (lifeLock) { try { if (running) lifeLock.wait(1000); } catch (InterruptedException e) { } }
        }
    }

    // ------------------------------------------------------------------ camera
    private HandlerThread camThread;
    private Handler camHandler;
    private Camera camera;                 // touched on camThread only
    private SurfaceTexture surface;
    private final Object camLock = new Object();
    private int camUsers = 0;              // guarded by camLock
    private volatile boolean camLive = false;      // from just before the camera opens until it is released
    private volatile String camBroken;
    private volatile boolean previewing = false;
    private int frameW, frameH, bufSize;
    private volatile int outW, outH;               // the video's size: the frame's, or half of it with hd
    private volatile boolean hdFailed = false;     // the camera gave no pictures at the large size: use the usual one
    private volatile String camSizes = "";
    private volatile String camInfo = "";

    private final Object jpegLock = new Object();  // latest encoded frame
    private byte[] latestJpeg;
    private long latestSeq = 0, latestTs = 0;
    private volatile long framesIn = 0, framesOut = 0;

    private final Object yuvLock = new Object();   // frame handed from the camera callback to the encoder
    private byte[] pendingYuv;
    private long pendingTs;
    private Camera pendingCam;

    private interface CamCall { void run() throws Exception; }

    private void onCam(final CamCall c, long ms) throws IOException {
        final Throwable[] err = new Throwable[1];
        final CountDownLatch done = new CountDownLatch(1);
        if (!camHandler.post(new Runnable() { public void run() {
            try { c.run(); } catch (Throwable t) { err[0] = t; } finally { done.countDown(); }
        }})) throw new CaptureException("the server is stopping");
        try { if (!done.await(ms, TimeUnit.MILLISECONDS)) throw new CaptureException("the camera does not answer"); }
        catch (InterruptedException e) { throw new CaptureException("interrupted"); }
        if (err[0] instanceof CaptureException) throw (CaptureException) err[0];
        if (err[0] != null) { Log.w(TAG, "camera", err[0]); throw new CaptureException("camera error: " + err[0].getMessage()); }
    }

    private static Camera.Size nearest(List<Camera.Size> sizes, int w, int h) {
        Camera.Size b = null;
        for (Camera.Size s : sizes)
            if (b == null || Math.abs(s.width * s.height - w * h) < Math.abs(b.width * b.height - w * h)) b = s;
        return b;
    }

    /** The stock camera app may still hold the camera for a moment after its screen is left: three tries, then say so. */
    private Camera openOnce() throws CaptureException {
        RuntimeException last = null;
        for (int i = 0; i < (opt.callPort == 0 ? 3 : 8) && running; i++) {     // pressing the button makes the stock app hold it for 2 s
            if (i > 0) SystemClock.sleep(opt.callPort == 0 ? 700 : 400);
            try {
                Camera c = Camera.open();
                if (c == null) throw new CaptureException("no camera found");
                return c;
            } catch (RuntimeException e) { last = e; log("camera open, try " + (i + 1) + ": " + e.getMessage()); }
        }
        if (!running) throw new CaptureException("the server is stopping");
        throw new CaptureException("camera busy: another app is using it" + (last == null ? "" : " (" + last.getMessage() + ")"));
    }

    private void openCamera() throws IOException {
        onCam(new CamCall() { public void run() throws Exception {
            if ((camera != null || opt.pattern && previewing) && camBroken == null) return;
            if (camera != null) releaseOnCam();
            if (!running) throw new CaptureException("the server is stopping");
            camLive = true;
            camBroken = null;
            if (!ui.showLive()) { camLive = false; ui.changed(); throw new CaptureException("refused: the LIVE sign can't be shown (the app is not on the display)"); }
            Camera c = null;
            if (opt.pattern) {
                frameW = opt.hd ? 1280 : opt.w; frameH = opt.hd ? 720 : opt.h;
                setOut();
                bufSize = frameW * frameH * 3 / 2;
                previewing = true;
                patternPreview();
                camInfo = "test picture " + frameW + "x" + frameH;
                return;
            }
            try {
                c = openOnce();
                camera = c;
                c.setErrorCallback(new Camera.ErrorCallback() { public void onError(int e, Camera cam) {
                    if (cam == camera) { camBroken = "the camera stopped (error " + e + ")"; error(camBroken); synchronized (jpegLock) { jpegLock.notifyAll(); } }
                }});
                Camera.Parameters p = c.getParameters();
                StringBuilder sb = new StringBuilder();
                for (Camera.Size s : p.getSupportedPreviewSizes()) sb.append(s.width).append('x').append(s.height).append(' ');
                camSizes = sb.toString().trim();
                boolean big = opt.hd && !hdFailed;
                Camera.Size ps = nearest(p.getSupportedPreviewSizes(), big ? 1280 : opt.w, big ? 720 : opt.h);
                p.setPreviewSize(ps.width, ps.height);
                p.setPreviewFormat(ImageFormat.NV21);
                int[] r = fpsRange(p.getSupportedPreviewFpsRange());
                if (r != null) p.setPreviewFpsRange(r[0], r[1]);
                Camera.Size pic = null;
                for (Camera.Size s : p.getSupportedPictureSizes()) if (pic == null || s.width * s.height > pic.width * pic.height) pic = s;
                if (pic != null) p.setPictureSize(pic.width, pic.height);
                p.setJpegQuality(90);
                List<String> fm = p.getSupportedFocusModes();
                if (fm != null && fm.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
                c.setParameters(p);
                frameW = ps.width; frameH = ps.height;
                setOut();
                bufSize = frameW * frameH * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
                surface = new SurfaceTexture(10);
                c.setPreviewTexture(surface);
                startPreviewOnCam();
                camInfo = frameW + "x" + frameH + " at " + (r == null ? "default" : r[0] / 1000 + "-" + r[1] / 1000) + " fps, stills "
                        + (pic == null ? "?" : pic.width + "x" + pic.height);
                log("camera on: " + camInfo);
            } catch (Throwable t) {
                releaseOnCam();
                if (t instanceof Exception) throw (Exception) t;
                throw new CaptureException("camera error: " + t);
            }
        }}, 15000);
    }

    private void setOut() {
        boolean half = frameW == 2 * opt.w && frameH == 2 * opt.h;
        outW = half ? opt.w : frameW; outH = half ? opt.h : frameH;
    }

    /** NV21 at half the width and height: each pixel the mean of two diagonal neighbours (cheap, and calmer than dropping three of four). */
    private static void halve(byte[] in, int w, int h, byte[] out) {
        int o = 0, hw = w / 2;
        for (int y = 0; y < h; y += 2) {
            int a = y * w, b = a + w + 1;
            for (int x = 0; x < hw; x++, a += 2, b += 2) out[o++] = (byte) (((in[a] & 255) + (in[b] & 255)) >> 1);
        }
        int uv = w * h;
        for (int y = 0; y < h / 2; y += 2) {
            int a = uv + y * w;
            for (int x = 0; x < hw; x += 2, a += 4) { out[o++] = in[a]; out[o++] = in[a + 1]; }
        }
    }

    /** The test picture: a moving bar on a grid of fine lines, at the video's rate. */
    private void patternPreview() {
        final int w = frameW, h = frameH;
        final byte[][] bufs = new byte[3][];
        for (int i = 0; i < 3; i++) {
            byte[] b = bufs[i] = new byte[bufSize];
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) b[y * w + x] = (byte) (x % 40 < 2 || y % 40 < 2 ? 30 : 90 + x * 120 / w);
            for (int k = w * h; k < bufSize; k++) b[k] = (byte) (k % 2 == 0 ? 110 : 150);
        }
        thread("pattern", new Runnable() { public void run() {
            int[] last = { -1, -1, -1 };
            for (int n = 0; previewing && running; n++) {
                byte[] b = bufs[n % 3];
                int x0 = n * 16 % (w - 32), old = last[n % 3];
                for (int y = h / 4; y < h / 2; y++) for (int x = 0; x < 32; x++) {
                    if (old >= 0) b[y * w + old + x] = (byte) 90;
                    b[y * w + x0 + x] = (byte) 235;
                }
                last[n % 3] = x0;
                framesIn++;
                synchronized (yuvLock) { pendingYuv = b; pendingTs = System.currentTimeMillis(); pendingCam = null; yuvLock.notifyAll(); }
                SystemClock.sleep(1000 / opt.fps);
            }
        }});
    }

    /** API 19 Glass gives a garbled preview unless a fixed 30 fps range is set; elsewhere the smallest range that reaches the cap. */
    private int[] fpsRange(List<int[]> ranges) {
        if (ranges == null) return null;
        int[] pick = null;
        for (int[] r : ranges) {
            if (Build.VERSION.SDK_INT >= 19 && r[0] == 30000 && r[1] == 30000) return r;
            if (r[1] >= opt.fps * 1000 && (pick == null || r[1] < pick[1] || (r[1] == pick[1] && r[0] > pick[0]))) pick = r;
        }
        return pick;
    }

    private void startPreviewOnCam() {
        final Camera c = camera;
        c.setPreviewCallbackWithBuffer(new Camera.PreviewCallback() {
            public void onPreviewFrame(byte[] data, Camera cam) {
                if (data == null) return;
                framesIn++;
                long now = System.currentTimeMillis();
                synchronized (yuvLock) {
                    if (pendingYuv != null && pendingCam == cam) cam.addCallbackBuffer(pendingYuv);   // drop the older one
                    pendingYuv = data; pendingTs = now; pendingCam = cam;
                    yuvLock.notifyAll();
                }
            }
        });
        for (int i = 0; i < 3; i++) c.addCallbackBuffer(new byte[bufSize]);
        c.startPreview();
        previewing = true;
    }

    /** On camThread. */
    private void releaseOnCam() {
        previewing = false;
        Camera c = camera;
        camera = null;
        synchronized (yuvLock) { pendingYuv = null; pendingCam = null; }
        if (c != null) {
            try { c.setPreviewCallbackWithBuffer(null); c.stopPreview(); } catch (RuntimeException e) { }
            c.release();
            log("camera off");
        }
        if (surface != null) { surface.release(); surface = null; }
        synchronized (jpegLock) { latestJpeg = null; }
        camLive = false;
        ui.changed();
    }

    /** Closes the camera unless someone (still) uses it. */
    private void closeCamera() {
        try {
            onCam(new CamCall() { public void run() {
                synchronized (camLock) { if (running && camUsers > 0) return; }
                if (camera != null || opt.pattern && previewing) releaseOnCam();
            }}, 8000);
        } catch (IOException e) { error(e.getMessage()); }
    }

    private void camAcquire() throws IOException {
        synchronized (camLock) { camUsers++; }
        try { openCamera(); } catch (IOException e) { camRelease(); throw e; }
    }
    private void camRelease() {
        boolean last;
        synchronized (camLock) { last = --camUsers <= 0; }
        if (last && running) closeCamera();       // when stopping, shutdown() closes it
    }

    /** NV21 -> JPEG at most opt.fps times a second, newest frame wins. */
    private void encoderLoop() {
        long lastEnc = 0;
        ByteArrayOutputStream bo = new ByteArrayOutputStream(64 * 1024);
        byte[] small = null;
        while (running) {
            final byte[] data; long ts; final Camera cam;
            synchronized (yuvLock) {
                while (pendingYuv == null && running) { try { yuvLock.wait(500); } catch (InterruptedException e) { } }
                if (!running) break;
                data = pendingYuv; ts = pendingTs; cam = pendingCam; pendingYuv = null;
            }
            long now = SystemClock.elapsedRealtime();
            if (now - lastEnc >= 750 / opt.fps) {     // 0.75 of the frame interval: tolerate jitter
                try {
                    byte[] src = data;
                    int w = frameW, h = frameH, bigQ = bigWanted;
                    if (outW != w) {
                        if (small == null || small.length != outW * outH * 3 / 2) small = new byte[outW * outH * 3 / 2];
                        halve(data, w, h, small);
                        src = small;
                    }
                    bo.reset();
                    new YuvImage(src, ImageFormat.NV21, outW, outH, null).compressToJpeg(new Rect(0, 0, outW, outH), opt.quality, bo);
                    byte[] j = bo.toByteArray();
                    synchronized (jpegLock) { latestJpeg = j; latestSeq++; latestTs = ts; jpegLock.notifyAll(); }
                    framesOut++;
                    lastEnc = now;
                    encMs += SystemClock.elapsedRealtime() - now;
                    if (bigQ > 0) {
                        bo.reset();
                        new YuvImage(data, ImageFormat.NV21, w, h, null).compressToJpeg(new Rect(0, 0, w, h), bigQ, bo);
                        synchronized (jpegLock) { bigJpeg = bo.toByteArray(); bigTs = ts; bigWanted = 0; bigSeq++; jpegLock.notifyAll(); }
                    }
                } catch (RuntimeException e) { log("encode: " + e); }
            }
            camHandler.post(new Runnable() { public void run() {
                if (previewing && cam != null && cam == camera && data.length == bufSize) cam.addCallbackBuffer(data);
            }});
        }
    }

    private volatile int bigWanted = 0;            // quality of the full-size frame someone waits for; 0 = nobody does
    private byte[] bigJpeg;                        // guarded by jpegLock, as are the next two
    private long bigSeq = 0, bigTs = 0;
    private volatile long encMs = 0;

    private byte[] takePicture() throws IOException {
        if (opt.pattern) synchronized (jpegLock) { return latestJpeg; }
        final byte[][] out = new byte[1][];
        final CountDownLatch done = new CountDownLatch(1);
        onCam(new CamCall() { public void run() throws Exception {
            if (camera == null) throw new CaptureException("the camera is closed");
            previewing = false;
            camera.takePicture(null, null, new Camera.PictureCallback() {
                public void onPictureTaken(byte[] data, Camera cam) {
                    out[0] = data;
                    done.countDown();
                    boolean others;
                    synchronized (camLock) { others = running && camUsers > 1; }
                    if (cam == camera && others) try { startPreviewOnCam(); } catch (RuntimeException e) { camBroken = "preview did not restart"; }
                }
            });
        }}, 8000);
        try { if (!done.await(12, TimeUnit.SECONDS)) throw new CaptureException("the camera gave no photo"); }
        catch (InterruptedException e) { throw new CaptureException("interrupted"); }
        if (out[0] == null) throw new CaptureException("the camera gave an empty photo");
        return out[0];
    }

    // ------------------------------------------------------------------ microphone
    private static final int RATE = 16000, CHUNK = 640;     // 20 ms of 16 kHz mono s16
    private final Object audioLock = new Object();
    private final List<ArrayBlockingQueue<Chunk>> audioClients = new ArrayList<ArrayBlockingQueue<Chunk>>();
    private Thread audioThread;                             // guarded by audioLock
    private int audioSource;
    private volatile boolean micLive = false;               // from just before the microphone opens until it is released
    private volatile String micError;
    private volatile long audioChunks = 0;
    private static class Chunk { final byte[] b; final long ts; Chunk(byte[] b, long ts) { this.b = b; this.ts = ts; } }
    private static final Chunk END = new Chunk(new byte[0], 0);

    private ArrayBlockingQueue<Chunk> audioSubscribe(int src) throws CaptureException {
        ArrayBlockingQueue<Chunk> q = new ArrayBlockingQueue<Chunk>(500);   // 10 s of slack
        synchronized (audioLock) {
            if (!running) throw new CaptureException("the server is stopping");
            if (audioThread != null && audioSource != src && !audioClients.isEmpty()) throw new CaptureException("microphone in use with another setting");
            audioClients.add(q);
            if (audioThread == null) startAudio(src);
        }
        return q;
    }
    private void startAudio(final int src) {      // audioLock held
        audioSource = src;
        audioThread = new Thread("audio") { public void run() { audioLoop(src); } };
        audioThread.start();
    }

    private void audioLoop(int src) {
        AudioRecord ar = null;
        boolean failed = false;
        micError = null;
        micLive = true;
        try {
            if (!ui.showLive()) throw new CaptureException("refused: the LIVE sign can't be shown (the app is not on the display)");
            if (opt.pattern) { patternAudio(); return; }
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            ar = new AudioRecord(src, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, RATE * 2));
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) throw new CaptureException("microphone busy or not available");
            ar.startRecording();
            if (ar.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new CaptureException("microphone busy: another app is using it");
            log("microphone on");
            while (running) {
                byte[] b = new byte[CHUNK];
                for (int got = 0; got < CHUNK; ) {
                    int n = ar.read(b, got, CHUNK - got);
                    if (n <= 0) throw new CaptureException("microphone read error " + n);
                    got += n;
                }
                long ts = System.currentTimeMillis() - 20;      // time of this chunk's first sample, roughly
                audioChunks++;
                synchronized (audioLock) {
                    if (audioClients.isEmpty()) break;
                    for (ArrayBlockingQueue<Chunk> q : audioClients) q.offer(new Chunk(b, ts));
                }
            }
        } catch (Throwable t) {
            failed = true;
            micError = t instanceof CaptureException ? t.getMessage() : "microphone error: " + t;
            error(micError);
        } finally {
            if (ar != null) { try { ar.stop(); } catch (IllegalStateException e) { } ar.release(); log("microphone off"); }
            synchronized (audioLock) {
                micLive = false;
                audioThread = null;
                if (failed || !running) {
                    for (ArrayBlockingQueue<Chunk> q : audioClients) q.offer(END);
                    audioClients.clear();
                } else if (!audioClients.isEmpty()) startAudio(src);    // someone subscribed while this thread was ending
            }
            ui.changed();
        }
    }

    private void patternAudio() {
        long next = SystemClock.elapsedRealtime();
        for (int n = 0; running; n += CHUNK / 2) {
            byte[] b = new byte[CHUNK];
            for (int k = 0; k < CHUNK / 2; k++) le(b, 2 * k, Math.round(300 * Math.sin(2 * Math.PI * 440 * (n + k) / RATE)), 2);
            audioChunks++;
            synchronized (audioLock) {
                if (audioClients.isEmpty()) return;
                for (ArrayBlockingQueue<Chunk> q : audioClients) q.offer(new Chunk(b, System.currentTimeMillis()));
            }
            next += 20;
            SystemClock.sleep(Math.max(0, next - SystemClock.elapsedRealtime()));
        }
    }

    /** n short beeps on the Glass's speaker: the wearer hears when listening starts (1) and ends (2). */
    private void beep(int n) {
        ToneGenerator tg = null;
        try {
            tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 90);
            for (int i = 0; i < n; i++) { tg.startTone(ToneGenerator.TONE_PROP_BEEP, 150); Thread.sleep(250); }
        } catch (Exception e) { log("beep: " + e); }
        finally { if (tg != null) tg.release(); }
    }

    private static byte[] wavHeader(long dataBytes) {
        long riff = dataBytes < 0 ? 0xFFFFFFFFL : 36 + dataBytes, data = dataBytes < 0 ? 0xFFFFFFFFL : dataBytes;
        byte[] h = new byte[44];
        put(h, 0, "RIFF"); le(h, 4, riff, 4); put(h, 8, "WAVE"); put(h, 12, "fmt ");
        le(h, 16, 16, 4); le(h, 20, 1, 2); le(h, 22, 1, 2); le(h, 24, RATE, 4); le(h, 28, RATE * 2, 4); le(h, 32, 2, 2); le(h, 34, 16, 2);
        put(h, 36, "data"); le(h, 40, data, 4);
        return h;
    }
    private static void put(byte[] b, int o, String s) { for (int i = 0; i < 4; i++) b[o + i] = (byte) s.charAt(i); }
    private static void le(byte[] b, int o, long v, int n) { for (int i = 0; i < n; i++) b[o + i] = (byte) (v >> (8 * i)); }

    // ------------------------------------------------------------------ clients
    private volatile int videoClients = 0, audioClientsN = 0;
    private final Set<Client> clients = new HashSet<Client>();

    private String status() throws JSONException {
        JSONObject j = new JSONObject();
        double t = tempC();
        int b = battery();
        j.put("app", "local.glasscam " + VERSION).put("uptime_s", (SystemClock.elapsedRealtime() - startMs) / 1000)
                .put("timeout_left_s", secondsLeft()).put("camera_on", camLive).put("mic_on", micLive)
                .put("showing", ui.showing()).put("display", liveText() == null ? "ready" : liveText())
                .put("video_clients", videoClients).put("audio_clients", audioClientsN)
                .put("frames_in", framesIn).put("frames_out", framesOut).put("audio_chunks", audioChunks)
                .put("serial", Build.SERIAL).put("button", opt.callPort != 0).put("test_picture", opt.pattern)
                .put("frame_size", frameW + "x" + frameH).put("camera_sizes", camSizes).put("encode_ms_total", encMs)
                .put("size", opt.w + "x" + opt.h).put("fps_cap", opt.fps).put("quality", opt.quality).put("camera_info", camInfo)
                .put("temp_c", Double.isNaN(t) ? -1 : t).put("battery", b).put("current_ma", currentMa())
                .put("last_error", lastError == null ? "" : lastError).put("device_ms", System.currentTimeMillis());
        return j.toString();
    }

    private class Client {
        private final Socket s;
        private OutputStream out;
        private boolean headSent = false;
        private volatile long writingSince = 0;

        Client(Socket s) { this.s = s; }

        void dropIfStuck(long now) {
            long w = writingSince;
            if (w > 0 && now - w > 8000) { log("dropping a client that stopped reading"); try { s.close(); } catch (IOException e) { } }
        }

        private void write(byte[] b, int n) throws IOException {
            writingSince = SystemClock.elapsedRealtime();
            try { out.write(b, 0, n); } finally { writingSince = 0; }
        }
        private void write(byte[] b) throws IOException { write(b, b.length); }

        private void head(String status, String type, long len, String extra) throws IOException {
            headSent = true;
            write(("HTTP/1.0 " + status + "\r\nContent-Type: " + type + "\r\nCache-Control: no-cache\r\nConnection: close\r\n"
                    + (len >= 0 ? "Content-Length: " + len + "\r\n" : "") + (extra == null ? "" : extra) + "\r\n").getBytes("UTF-8"));
        }
        private void text(String status, String body) throws IOException {
            byte[] b = body.getBytes("UTF-8");
            head(status, body.startsWith("{") ? "application/json" : "text/plain; charset=utf-8", b.length, null);
            write(b);
        }

        void handle() {
            synchronized (clients) { clients.add(this); }
            String path = "?";
            try {
                s.setTcpNoDelay(true);
                s.setSoTimeout(10000);
                out = s.getOutputStream();
                InputStream in = s.getInputStream();
                String line = readLine(in);
                if (line == null) return;
                for (int i = 0; i < 100; i++) { String h = readLine(in); if (h == null || h.length() == 0) break; }
                String[] parts = line.split(" ");
                String target = parts.length > 1 ? parts[1] : "/";
                int qi = target.indexOf('?');
                path = qi >= 0 ? target.substring(0, qi) : target;
                Map<String, String> q = query(qi >= 0 ? target.substring(qi + 1) : "");
                if (path.equals("/status")) text("200 OK", status());
                else if (path.equals("/time")) text("200 OK", "{\"ms\":" + System.currentTimeMillis() + "}");
                else if (path.equals("/stop")) { text("200 OK", "{\"stopping\":true}"); Streamer.this.stop("asked to stop"); }
                else if (path.equals("/video.mjpeg")) video();
                else if (path.equals("/snap.jpg")) snap(q);
                else if (path.equals("/frame.jpg")) frame(q);
                else if (path.equals("/audio.wav")) audio(q);
                else if (path.equals("/play")) play(q, in);
                else text("404 Not Found", "endpoints: /video.mjpeg /snap.jpg /frame.jpg /audio.wav?secs=N /play?rate=N /status /time /stop\n");
            } catch (CaptureException e) {
                if (!e.getMessage().equals(lastError)) error(e.getMessage());
                if (!headSent) try { text("503 Service Unavailable", e.getMessage() + "\n"); } catch (IOException e2) { }
            } catch (IOException e) {
                // the client went away
            } catch (Throwable t) {
                Log.e(TAG, "client " + path, t);
                if (!headSent) try { text("500 Internal Server Error", t + "\n"); } catch (IOException e2) { }
            } finally {
                synchronized (clients) { clients.remove(this); }
                try { s.close(); } catch (IOException e) { }
            }
        }

        private void video() throws IOException {
            // a small send buffer queues at most about one frame, so newer frames replace stale ones instead of waiting
            s.setSendBufferSize(16 * 1024);
            camAcquire();
            synchronized (clients) { videoClients++; }
            try {
                long seen;
                synchronized (jpegLock) { seen = latestSeq; }
                boolean first = true;
                while (running) {
                    byte[] j; long ts;
                    synchronized (jpegLock) {
                        long end = SystemClock.elapsedRealtime() + 5000;
                        while (running && camBroken == null && (latestSeq == seen || latestJpeg == null)) {
                            long left = end - SystemClock.elapsedRealtime();
                            if (left <= 0) {
                                if (opt.hd && !hdFailed && first) { hdFailed = true; log("no pictures at the large size"); throw new CaptureException("the camera gives no pictures at the large size: try again"); }
                                throw new CaptureException("the camera gives no pictures");
                            }
                            try { jpegLock.wait(left); } catch (InterruptedException e) { return; }
                        }
                        if (!running) break;
                        if (camBroken != null) throw new CaptureException(camBroken);
                        j = latestJpeg; ts = latestTs; seen = latestSeq;
                    }
                    if (first) { head("200 OK", "multipart/x-mixed-replace; boundary=glassframe", -1, null); first = false; }
                    write(("--glassframe\r\nContent-Type: image/jpeg\r\nContent-Length: " + j.length + "\r\nX-Timestamp: " + ts
                            + "\r\nX-Seq: " + seen + "\r\n\r\n").getBytes("UTF-8"));
                    write(j);
                    write(new byte[] { '\r', '\n' });
                }
            } finally {
                synchronized (clients) { videoClients--; }
                camRelease();
            }
        }

        private void snap(Map<String, String> q) throws IOException {
            byte[] j;
            synchronized (snapLock) {
                camAcquire();
                try {
                    // ~1.5 s of preview lets exposure and white balance settle; a camera already running has settled
                    long t0 = SystemClock.elapsedRealtime(), in0 = framesIn, settle = videoClients > 0 ? 200 : 1500;
                    while (running && SystemClock.elapsedRealtime() - t0 < settle) SystemClock.sleep(50);
                    if (framesIn == in0) throw new CaptureException("the camera gives no pictures");
                    if ("preview".equals(q.get("size"))) synchronized (jpegLock) { j = latestJpeg; }
                    else j = takePicture();
                } finally {
                    camRelease();       // the camera is off before the transfer starts
                }
            }
            if (j == null) throw new CaptureException("the camera gave no photo");
            log("still: " + j.length + " bytes");
            head("200 OK", "image/jpeg", j.length, "X-Timestamp: " + System.currentTimeMillis() + "\r\n");
            for (int o = 0; o < j.length; o += 16384) {      // in pieces, so that a slow transfer is not taken for a stuck one
                writingSince = SystemClock.elapsedRealtime();
                try { out.write(j, o, Math.min(16384, j.length - o)); } finally { writingSince = 0; }
            }
        }

        /** The next frame at the camera's full video size. Only while the video runs: this never turns the camera on. */
        private void frame(Map<String, String> q) throws IOException {
            int quality = 85;
            if (q.containsKey("quality")) try { quality = Math.max(10, Math.min(95, Integer.parseInt(q.get("quality")))); } catch (NumberFormatException e) { }
            if (videoClients == 0) throw new CaptureException("the video is not running");
            byte[] j; long ts;
            synchronized (jpegLock) {
                long seen = bigSeq, end = SystemClock.elapsedRealtime() + 3000;
                while (running && bigSeq == seen) {
                    bigWanted = quality;
                    long left = end - SystemClock.elapsedRealtime();
                    if (left <= 0) throw new CaptureException("the camera gives no pictures");
                    try { jpegLock.wait(left); } catch (InterruptedException e) { return; }
                }
                if (!running) throw new CaptureException("the server is stopping");
                j = bigJpeg; ts = bigTs;
            }
            head("200 OK", "image/jpeg", j.length, "X-Timestamp: " + ts + "\r\nX-Size: " + frameW + "x" + frameH + "\r\n");
            write(j);
        }

        /** Plays the request's body, 16-bit mono samples until the computer closes its side, on the Glass's speaker. */
        private void play(Map<String, String> q, InputStream in) throws IOException {
            int rate = 24000;
            if (q.containsKey("rate")) try { rate = Integer.parseInt(q.get("rate")); } catch (NumberFormatException e) { }
            if (rate < 8000 || rate > 48000) { text("400 Bad Request", "bad rate\n"); return; }
            int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(min, rate / 2), AudioTrack.MODE_STREAM);
            long bytes = 0;
            try {
                if (t.getState() != AudioTrack.STATE_INITIALIZED) throw new CaptureException("the speaker is not available");
                t.play();
                byte[] b = new byte[4096];
                int have = 0;
                for (int n; running && (n = in.read(b, have, b.length - have)) >= 0; ) {
                    have += n;
                    int whole = have & ~1;
                    if (whole > 0) t.write(b, 0, whole);
                    if (have > whole) b[0] = b[whole];
                    have -= whole;
                    bytes += whole;
                }
                t.write(new byte[rate / 5 * 2], 0, rate / 5 * 2);     // push the last words out of a buffer that is not full
                long end = SystemClock.elapsedRealtime() + 1500, frames = bytes / 2;
                while (running && (t.getPlaybackHeadPosition() & 0xFFFFFFFFL) < frames && SystemClock.elapsedRealtime() < end) SystemClock.sleep(20);
                text("200 OK", "played " + bytes / 2 * 1000 / rate + " ms\n");
            } finally {
                t.release();
            }
        }

        private void audio(Map<String, String> q) throws IOException {
            int secs = 0;
            if (q.containsKey("secs")) try { secs = Integer.parseInt(q.get("secs")); } catch (NumberFormatException e) { text("400 Bad Request", "bad secs\n"); return; }
            long total = secs > 0 ? (long) secs * RATE * 2 : -1;
            boolean cue = "1".equals(q.get("beep"));
            if (cue) beep(1);
            ArrayBlockingQueue<Chunk> qq = audioSubscribe("voice".equals(q.get("src")) ? MediaRecorder.AudioSource.VOICE_RECOGNITION : MediaRecorder.AudioSource.MIC);
            synchronized (clients) { audioClientsN++; }
            try {
                Chunk c = qq.poll(6, TimeUnit.SECONDS);
                if (c == null || c == END) throw new CaptureException(micError != null ? micError : "the microphone did not start");
                head("200 OK", "audio/wav", total < 0 ? -1 : 44 + total, "X-Timestamp: " + c.ts + "\r\n");
                write(wavHeader(total));
                long sent = 0;
                while (running && c != null && c != END) {
                    int n = c.b.length;
                    if (total >= 0 && sent + n > total) n = (int) (total - sent);
                    write(c.b, n);
                    sent += n;
                    if (total >= 0 && sent >= total) break;
                    c = qq.poll(5, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                // stopping
            } finally {
                synchronized (clients) { audioClientsN--; }
                synchronized (audioLock) { audioClients.remove(qq); }
            }
            if (cue) beep(2);
        }
    }
    private final Object snapLock = new Object();

    private static Map<String, String> query(String q) {
        Map<String, String> m = new HashMap<String, String>();
        for (String kv : q.split("&")) { int i = kv.indexOf('='); if (i > 0) m.put(kv.substring(0, i), kv.substring(i + 1)); }
        return m;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int c; (c = in.read()) >= 0; ) {
            if (c == '\n') return sb.toString().trim();
            if (sb.length() > 4096) throw new IOException("line too long");
            sb.append((char) c);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }
}
