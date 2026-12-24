package local.glasscam;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The only screen of local.glasscam. It says "ready", or a large red "LIVE: camera" / "LIVE: microphone" while either
 * is in use. The server lives exactly as long as this screen: when it is left (swipe down, another app, display off),
 * the server stops and the camera and microphone close.
 *
 *   am start -n local.glasscam/.MainActivity --es allow 192.168.1.10 [--ei timeout 300] [--ei port 8090]
 *            [--es size 640x360] [--ei fps 15] [--ei quality 60] [--ei maxtemp 60] [--ei minbattery 20]
 *            [--ez hd true] [--ez pattern true]
 *   am start -n local.glasscam/.MainActivity --es cmd stop
 *
 * Starting from the Glass, by holding its camera button (ButtonReceiver):
 *   ... --es cmd button-on --es allow 192.168.1.10 --ei call 8091 [--es token T] [the other options above]
 *   ... --es cmd button-off
 *   ... --es cmd press       does what holding the button does (for tests)
 *   ... --es cmd wifi-sleep [--ei policy 0|1|2]   says, or sets, whether the Wi-Fi stays on while the Glass sleeps (WifiSleep)
 * On a hold, the app starts and calls the first listed computer that answers on port 'call'; that computer then connects.
 */
public class MainActivity extends Activity implements Streamer.Ui {
    static final String TAG = "glasscam";
    private static final int READY = Color.rgb(200, 200, 200), RED = Color.rgb(255, 32, 32), DIM = Color.rgb(130, 130, 130);

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView title, detail;
    private Streamer streamer;
    private volatile boolean visible = false, focused = false;
    private volatile long begunMs = 0;
    private static final int FRONT_MS = 5000;       // how long the display and this screen may take to come up
    private volatile boolean ended = false;
    private boolean pressing = false;       // the camera button went down while this screen had it

    private final Runnable leftScreen = new Runnable() { public void run() {
        if (!visible) end("the app's screen was left or the display went off");
    }};
    private final Runnable tick = new Runnable() { public void run() {
        refresh();
        if (!ended) main.postDelayed(this, 1000);
    }};
    private final Runnable close = new Runnable() { public void run() { finish(); } };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        l.setPadding(20, 20, 20, 20);
        l.setBackgroundColor(Color.BLACK);
        title = new TextView(this);
        title.setGravity(Gravity.CENTER);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        detail = new TextView(this);
        detail.setGravity(Gravity.CENTER);
        detail.setTextColor(DIM);
        detail.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 26);
        l.addView(title);
        l.addView(detail);
        setContentView(l);
        if (b != null) { ended = true; finish(); return; }     // a re-created screen
        begin(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (ended) { main.removeCallbacksAndMessages(null); begin(i); return; }      // the last message is still showing
        String cmd = i.getStringExtra("cmd");
        if ("stop".equals(cmd)) end("asked to stop (am start)");
        else if ("button".equals(cmd) || "press".equals(cmd)) end("camera button held again");
        // any other start while running changes nothing: stop first, then start with the new options
    }

    private void begin(Intent i) {
        String cmd = i.getStringExtra("cmd");
        ended = true;
        streamer = null;
        if ("stop".equals(cmd)) { finish(); return; }          // nothing running
        try {
            if ("button-on".equals(cmd)) {
                ButtonSetup.on(this, i);
                message("button is on", "hold the camera button to start the live view");
                return;
            }
            if ("button-off".equals(cmd)) {
                ButtonSetup.off(this);
                message("button is off", "holding the camera button records a video again");
                return;
            }
            if ("wifi-sleep".equals(cmd)) { message("Wi-Fi in sleep", WifiSleep.apply(this, i)); return; }
            if ("press".equals(cmd)) {                         // the same way in as a real hold, for this app only
                long t = SystemClock.uptimeMillis();
                sendOrderedBroadcast(new Intent(Intent.ACTION_CAMERA_BUTTON).setClass(this, ButtonReceiver.class).putExtra(Intent.EXTRA_KEY_EVENT,
                        new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CAMERA, 1, 0, -1, 0, KeyEvent.FLAG_LONG_PRESS)), null);
                finish();
                return;
            }
            if ("button".equals(cmd)) {
                if (!ButtonSetup.isOn(this)) { message("not started", "the button is not set up"); return; }
                i = ButtonSetup.start(this);
            } else i.removeExtra("call");                      // started by a computer: it needs no call
            streamer = new Streamer(getApplicationContext(), Streamer.Options.from(i), this);
        } catch (IllegalArgumentException e) {
            message("not started", e.getMessage());
            return;
        }
        String refused = streamer.start();
        if (refused != null) {
            streamer = null;
            message("not started", refused);
            return;
        }
        ended = false;
        begunMs = SystemClock.elapsedRealtime();
        light();
        refresh();
        main.postDelayed(tick, 1000);
    }

    /** Lights a dark display. From then on this screen's own flag keeps it lit; the lock lapses by itself. */
    @SuppressWarnings("deprecation")
    private void light() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm.isScreenOn()) return;
        pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, TAG + " display").acquire(FRONT_MS);
    }

    @Override protected void onResume() { super.onResume(); visible = true; main.removeCallbacks(leftScreen); }

    @Override public void onWindowFocusChanged(boolean has) { super.onWindowFocusChanged(has); focused = has; }

    // Starting while the display is asleep can bounce through onStop once, hence the grace, longer just after a start. No
    // capture can begin while the screen is not showing (showLive returns false then).
    @Override protected void onStop() {
        super.onStop();
        visible = false;
        main.removeCallbacks(leftScreen);
        main.postDelayed(leftScreen, Math.max(1500, begunMs + FRONT_MS - SystemClock.elapsedRealtime()));
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        visible = false;
        ended = true;
        main.removeCallbacksAndMessages(null);
        if (streamer != null) streamer.stop("the app was closed");
    }

    /**
     * Hold = stop (or start again, once stopped). Click = the Glass's normal photo: let go of the camera, then hand the
     * click to the stock app. Which of the two it is only shows later, so the key is kept here until then. The rest of the
     * hold that started this screen arrives as repeats without a first press, and is ignored.
     */
    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (code != KeyEvent.KEYCODE_CAMERA) return super.onKeyDown(code, e);
        if (e.getRepeatCount() == 0) { pressing = true; e.startTracking(); }
        return true;
    }

    @Override public boolean onKeyLongPress(int code, KeyEvent e) {
        if (code != KeyEvent.KEYCODE_CAMERA) return super.onKeyLongPress(code, e);
        pressing = false;
        if (!ended) end("camera button held again");
        else if (ButtonSetup.isOn(this)) { main.removeCallbacksAndMessages(null); begin(new Intent().putExtra("cmd", "button")); }
        return true;
    }

    @Override public boolean onKeyUp(int code, KeyEvent e) {
        if (code != KeyEvent.KEYCODE_CAMERA) return super.onKeyUp(code, e);
        if (pressing && !e.isCanceled()) {
            if (streamer != null) { streamer.stop("camera button pressed"); streamer.awaitStopped(3000); }
            sendOrderedBroadcast(new Intent(Intent.ACTION_CAMERA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, e), null);
        }
        pressing = false;
        return true;
    }

    private void end(String why) {
        if (streamer != null) streamer.stop(why);   // stopped() below then closes this screen
        else finish();
    }

    /** Not running: show why for a few seconds, then close. */
    private void message(String big, String small) {
        Log.i(TAG, big + ": " + small);
        ended = true;
        title.setTextColor(READY);
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 50);
        title.setText(big);
        detail.setText(small);
        main.postDelayed(close, 5000);
    }

    private void refresh() {
        if (streamer == null || ended) return;
        String live = streamer.liveText();
        if (live != null) {
            title.setTextColor(RED);
            title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 76);
            title.setText(live);
        } else {
            title.setTextColor(READY);
            title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 64);
            title.setText(streamer.idleText());
        }
        int left = streamer.secondsLeft();
        String err = streamer.recentError(), idle = live == null ? streamer.idleDetail() : null;
        if (idle != null) { detail.setText(idle); return; }
        detail.setText((err != null ? err + "\n" : live == null ? "camera and microphone are off\n" : "")
                + "stops in " + left / 60 + ":" + (left % 60 < 10 ? "0" : "") + left % 60);
    }

    // ---- Streamer.Ui (called from the server's threads)

    /** This screen is in front on a lit display. */
    private boolean inFront() { return visible && focused && ((PowerManager) getSystemService(POWER_SERVICE)).isScreenOn(); }

    /**
     * Puts the current live state on the display and waits until it is there. False if this screen isn't showing. After a
     * start from a dark display the computer can be quicker than the display, so just after a start this waits for the display first.
     */
    @Override public boolean showLive() {
        while (!inFront() && !ended && SystemClock.elapsedRealtime() - begunMs < FRONT_MS) SystemClock.sleep(30);
        if (!inFront()) return false;
        final CountDownLatch done = new CountDownLatch(1);
        main.post(new Runnable() { public void run() {
            refresh();
            title.postDelayed(new Runnable() { public void run() { done.countDown(); } }, 50);
        }});
        try { return done.await(2, TimeUnit.SECONDS) && inFront(); } catch (InterruptedException e) { return false; }
    }

    @Override public void changed() {
        main.post(new Runnable() { public void run() { refresh(); } });
    }

    @Override public boolean showing() { return visible; }

    @Override public void stopped(final String why) {
        main.post(new Runnable() { public void run() {
            if (isFinishing() || ended) { finish(); return; }
            message("stopped", why);
            if (!why.startsWith("camera button") && !why.startsWith("asked") && !why.startsWith("time is up") && !why.startsWith("the computer closed")) return;
            main.removeCallbacks(close);        // an ordinary end: a short goodbye is enough
            main.postDelayed(close, 1500);
        }});
    }
}
