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

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    protected boolean onKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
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
