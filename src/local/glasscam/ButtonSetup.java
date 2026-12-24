package local.glasscam;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.util.Map;

/**
 * What holding the camera button starts: the start options given once with cmd button-on, kept in the app's private
 * settings. No settings = the button does nothing here and the stock app keeps it.
 */
class ButtonSetup {
    private static final String[] TEXT = { "allow", "size", "token" };
    private static final String[] NUMBERS = { "port", "timeout", "fps", "quality", "maxtemp", "minbattery", "call" };
    private static final String[] FLAGS = { "hd", "pattern" };

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("button", Context.MODE_PRIVATE); }

    static boolean isOn(Context c) { return prefs(c).contains("allow"); }

    static void off(Context c) { prefs(c).edit().clear().commit(); }

    /** Checks the options, then keeps them. Throws IllegalArgumentException if they can't start a live view. */
    static void on(Context c, Intent i) {
        Streamer.Options o = Streamer.Options.from(i);
        if (o.callPort == 0) throw new IllegalArgumentException("no 'call' port: the computer would not know");
        SharedPreferences.Editor e = prefs(c).edit().clear();
        for (String k : TEXT) if (i.hasExtra(k)) e.putString(k, i.getStringExtra(k));
        for (String k : NUMBERS) if (i.hasExtra(k)) e.putInt(k, i.getIntExtra(k, 0));
        for (String k : FLAGS) if (i.hasExtra(k)) e.putBoolean(k, i.getBooleanExtra(k, false));
        if (!e.commit()) throw new IllegalArgumentException("the settings could not be saved");
    }

    /** The kept options as a start request. */
    static Intent start(Context c) {
        Intent i = new Intent();
        for (Map.Entry<String, ?> e : prefs(c).getAll().entrySet()) {
            Object v = e.getValue();
            if (v instanceof String) i.putExtra(e.getKey(), (String) v);
            else if (v instanceof Integer) i.putExtra(e.getKey(), (Integer) v);
            else if (v instanceof Boolean) i.putExtra(e.getKey(), (Boolean) v);
        }
        return i;
    }
}
