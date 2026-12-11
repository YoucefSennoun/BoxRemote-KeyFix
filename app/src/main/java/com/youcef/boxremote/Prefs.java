package com.youcef.boxremote;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.KeyEvent;

/** Small typed wrapper around SharedPreferences. */
final class Prefs {

    static final int MODE_AUTO = 0;
    static final int MODE_ROOT = 1;
    static final int MODE_ADB = 2;
    static final int MODE_ACCESSIBILITY = 3;

    static final int SLOT_UP = 1;
    static final int SLOT_DOWN = 2;

    static final int PORT = 8080;

    private static final String FILE = "boxremote";

    private Prefs() {
    }

    private static SharedPreferences sp(Context context) {
        return context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static int getMode(Context context) {
        return sp(context).getInt("mode", MODE_AUTO);
    }

    static void setMode(Context context, int mode) {
        sp(context).edit().putInt("mode", mode).apply();
    }

    static int getMapUp(Context context) {
        return sp(context).getInt("map_up", 0);
    }

    static int getMapUpScan(Context context) {
        return sp(context).getInt("map_up_scan", 0);
    }

    static int getMapDown(Context context) {
        return sp(context).getInt("map_down", 0);
    }

    static int getMapDownScan(Context context) {
        return sp(context).getInt("map_down_scan", 0);
    }

    static void setMapping(Context context, int slot, int keyCode, int scanCode) {
        SharedPreferences.Editor e = sp(context).edit();
        if (slot == SLOT_UP) {
            e.putInt("map_up", keyCode).putInt("map_up_scan", scanCode);
        } else {
            e.putInt("map_down", keyCode).putInt("map_down_scan", scanCode);
        }
        e.apply();
    }

    static int getMapping(Context context, int slot) {
        return slot == SLOT_UP ? getMapUp(context) : getMapDown(context);
    }

    static int getMappingScan(Context context, int slot) {
        return slot == SLOT_UP ? getMapUpScan(context) : getMapDownScan(context);
    }

    static void clearMapping(Context context, int slot) {
        SharedPreferences.Editor e = sp(context).edit();
        if (slot == SLOT_UP) {
            e.remove("map_up").remove("map_up_scan");
        } else {
            e.remove("map_down").remove("map_down_scan");
        }
        e.apply();
    }

    static void setBootEnabled(Context context, boolean enabled) {
        sp(context).edit().putBoolean("boot", enabled).apply();
    }

    static boolean isBootEnabled(Context context) {
        return sp(context).getBoolean("boot", false);
    }

    static boolean isAccessibilityConfirmed(Context context) {
        return sp(context).getBoolean("access_confirmed", false);
    }

    static void setAccessibilityConfirmed(Context context, boolean confirmed) {
        sp(context).edit().putBoolean("access_confirmed", confirmed).apply();
    }

    static String keyLabel(int keyCode) {
        if (keyCode == 0) {
            return "Not set";
        }
        String name = KeyEvent.keyCodeToString(keyCode);
        if (name.startsWith("KEYCODE_")) {
            name = name.substring("KEYCODE_".length());
        }
        return name + "  (" + keyCode + ")";
    }

    static String modeLabel(int mode) {
        switch (mode) {
            case MODE_ROOT:
                return "Root";
            case MODE_ADB:
                return "Local ADB";
            case MODE_ACCESSIBILITY:
                return "Accessibility";
            default:
                return "Auto";
        }
    }
}
