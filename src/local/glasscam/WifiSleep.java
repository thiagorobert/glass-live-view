package local.glasscam;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;

/**
 * Android's own setting "Keep Wi-Fi on during sleep", for a Glass that has no screen to change it on. Android turns the
 * Wi-Fi off some time after the display goes dark (wifi_idle_ms, 15 minutes unless changed, and 2 minutes more), and on again
 * with the display.
 * Kept by Android across restarts, also when this app is gone.
 */
class WifiSleep {
    private static final String[] MEANING = { "off in sleep, also on the charger", "off in sleep, on while charging", "always on" };

    /** Sets the policy if one is given; returns what holds now and what held before. */
    static String apply(Context c, Intent i) {
        if (Build.VERSION.SDK_INT >= 17) throw new IllegalArgumentException("on this Android version only adb can change it: settings put global wifi_sleep_policy");
        ContentResolver r = c.getContentResolver();
        String was = Settings.System.getString(r, Settings.System.WIFI_SLEEP_POLICY);
        if (i.hasExtra("policy")) {
            int p = i.getIntExtra("policy", -1);
            if (p < 0 || p > 2) throw new IllegalArgumentException("policy must be 0, 1 or 2");
            Settings.System.putInt(r, Settings.System.WIFI_SLEEP_POLICY, p);
        }
        int now = Settings.System.getInt(r, Settings.System.WIFI_SLEEP_POLICY, 2);
        return (now >= 0 && now <= 2 ? MEANING[now] : "unknown") + " [" + now + ", was " + (was == null ? "unset" : was) + ", after "
                + Settings.Secure.getLong(r, "wifi_idle_ms", 900000) / 1000 + " s]";
    }
}
