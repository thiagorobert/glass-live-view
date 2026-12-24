package local.glasscam;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
 *   am start -n local.glasscam/.MainActivity --es cmd stop
 */
public class MainActivity extends Activity implements Streamer.Ui {
    static final String TAG = "glasscam";
    private static final int READY = Color.rgb(200, 200, 200), RED = Color.rgb(255, 32, 32), DIM = Color.rgb(130, 130, 130);

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView title, detail;
    private Streamer streamer;
    private volatile boolean visible = false;
    private boolean ended = false;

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
        Intent i = getIntent();
        if (b != null || "stop".equals(i.getStringExtra("cmd"))) {   // a stop with nothing running, or a re-created screen
            ended = true;
            finish();
            return;
        }
        Streamer.Options o;
        try {
            o = Streamer.Options.from(i);
        } catch (IllegalArgumentException e) {
            message("not started", e.getMessage());
            return;
        }
        streamer = new Streamer(getApplicationContext(), o, this);
        String refused = streamer.start();
        if (refused != null) {
            streamer = null;
            message("not started", refused);
            return;
        }
        refresh();
        main.postDelayed(tick, 1000);
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if ("stop".equals(i.getStringExtra("cmd"))) end("asked to stop (am start)");
        // any other start while running changes nothing: stop first, then start with the new options
    }

    @Override protected void onResume() { super.onResume(); visible = true; main.removeCallbacks(leftScreen); }

    // Starting while the display is asleep can bounce through onStop once, hence the short grace. No capture can begin
    // while the screen is not showing (showLive returns false then).
    @Override protected void onStop() {
        super.onStop();
        visible = false;
        main.removeCallbacks(leftScreen);
        main.postDelayed(leftScreen, 1500);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        visible = false;
        ended = true;
        main.removeCallbacksAndMessages(null);
        if (streamer != null) streamer.stop("the app was closed");
    }

    /** The Glass's own camera button always wins: let go of the camera, then leave the key to the system. */
    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_CAMERA) {
            if (streamer != null) { streamer.stop("camera button pressed"); streamer.awaitStopped(2000); }
            return false;
        }
        return super.onKeyDown(code, e);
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
            title.setText("ready");
        }
        int left = streamer.secondsLeft();
        String err = streamer.recentError();
        detail.setText((err != null ? err + "\n" : live == null ? "camera and microphone are off\n" : "")
                + "stops in " + left / 60 + ":" + (left % 60 < 10 ? "0" : "") + left % 60);
    }

    // ---- Streamer.Ui (called from the server's threads)

    /** Puts the current live state on the display and waits until it is there. False if this screen isn't showing. */
    @Override public boolean showLive() {
        if (!visible) return false;
        final CountDownLatch done = new CountDownLatch(1);
        main.post(new Runnable() { public void run() {
            refresh();
            title.postDelayed(new Runnable() { public void run() { done.countDown(); } }, 50);
        }});
        try { return done.await(2, TimeUnit.SECONDS) && visible; } catch (InterruptedException e) { return false; }
    }

    @Override public void changed() {
        main.post(new Runnable() { public void run() { refresh(); } });
    }

    @Override public boolean showing() { return visible; }

    @Override public void stopped(final String why) {
        main.post(new Runnable() { public void run() {
            if (isFinishing() || ended) { finish(); return; }
            message("stopped", why);
            main.removeCallbacks(close);
            main.postDelayed(close, 1500);
        }});
    }
}
