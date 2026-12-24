package local.glasscam;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import android.view.KeyEvent;

/**
 * Holding the Glass's camera button starts the live view, once that has been switched on (MainActivity, cmd button-on).
 *
 * The Glass announces the button in one ordered broadcast: a hold carries a long-press key event, a click does not. The
 * stock app listens without a priority; this receiver goes first and takes the hold (instead of the stock video recording).
 * A click is left alone, so it takes the normal photo. Nothing runs between presses, so waiting for one costs no battery.
 */
public class ButtonReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        if (!Intent.ACTION_CAMERA_BUTTON.equals(i.getAction())) return;      // e.g. the wake-up after a force-stop
        KeyEvent e = (KeyEvent) i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        if (e == null || !e.isLongPress() || !ButtonSetup.isOn(c)) return;
        if (isOrderedBroadcast()) abortBroadcast();
        Log.i(MainActivity.TAG, "camera button held");
        c.startActivity(new Intent(c, MainActivity.class).putExtra("cmd", "button").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }
}
