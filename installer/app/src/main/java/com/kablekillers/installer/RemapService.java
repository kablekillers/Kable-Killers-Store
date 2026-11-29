package com.kablekillers.installer;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Runs on the TV (KK Installer installs a copy of itself there). Watches remote buttons and,
 * for buttons the user has remapped (e.g. Netflix), opens the chosen app instead.
 * Set up from the phone: RemapReceiver stores the mapping; learn mode logs the next button.
 */
public class RemapService extends AccessibilityService {
    static final String PREFS = "kk_remap";
    static final String TAG = "KKRemote";

    // Home screens / system UI that should never count as "the app the button opened".
    private static final String[] NOT_APPS = {
            "com.amazon.tv.launcher", "com.amazon.firehomestarter", "com.google.android.apps.tv.launcherx",
            "com.google.android.tungsten.setupwraith", "com.android.systemui", "com.android.tv.settings",
            "com.amazon.tv.settings.v2", "com.kablekillers.installer", "android"};

    private long lastSelectAt;   // last OK/Enter press: an app opened right after this was opened on purpose
    private long lastRedirectAt;

    /**
     * Fire TV handles its app buttons (Netflix, Prime Video...) inside the system, so the press
     * itself never reaches us. Instead we notice the app opening without an OK press just before
     * it (so it came from its remote button) and open the chosen app instead.
     */
    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence cs = event.getPackageName();
        if (cs == null) return;
        String pkg = cs.toString();
        for (String n : NOT_APPS) if (n.equals(pkg)) return;
        long now = System.currentTimeMillis();
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);

        if (p.getBoolean("learn", false) && now - lastSelectAt > 2500) {
            p.edit().putBoolean("learn", false).apply();
            Log.i(TAG, "LEARNEDAPP " + pkg);
            launchHome();
            return;
        }
        String target = p.getString("r" + pkg, null);
        if (target == null || target.equals(pkg)) return;
        if (now - lastSelectAt < 2500 || now - lastRedirectAt < 3000) return; // opened on purpose / just redirected
        lastRedirectAt = now;
        launch(target);
    }

    private void launchHome() {
        try {
            startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    protected boolean onKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A) {
            lastSelectAt = System.currentTimeMillis();
        }
        if (code == KeyEvent.KEYCODE_POWER) return false;
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);

        if (p.getBoolean("learn", false)) {
            // Report the next button pressed so the phone can offer to remap it; swallow it.
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                p.edit().putBoolean("learn", false).putInt("swallowUp", code).apply();
                Log.i(TAG, "LEARNED " + code + " " + KeyEvent.keyCodeToString(code));
            }
            return true;
        }
        if (e.getAction() == KeyEvent.ACTION_UP && p.getInt("swallowUp", -1) == code) {
            p.edit().remove("swallowUp").apply();
            return true;
        }

        String target = p.getString("k" + code, null);
        if (target == null) return false;
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) launch(target);
        return true; // swallow down + up so the original app (e.g. Netflix) doesn't open
    }

    private void launch(String pkg) {
        PackageManager pm = getPackageManager();
        Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = pm.getLaunchIntentForPackage(pkg);
        if (i == null) {
            Log.w(TAG, "NOT INSTALLED " + pkg);
            return;
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(i);
        } catch (Exception ex) {
            Log.w(TAG, "LAUNCH FAILED " + pkg + " " + ex);
        }
    }
}
