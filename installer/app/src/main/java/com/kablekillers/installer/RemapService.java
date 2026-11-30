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
    private String foreground = "";   // app currently on screen (home screens included)
    private String intended = "";     // app the user opened on purpose; left alone until they leave it

    /** Keyboards and system overlays pop up inside apps; they shouldn't count as switching apps. */
    private static boolean isOverlay(String pkg) {
        String p = pkg.toLowerCase(java.util.Locale.US);
        return p.contains("inputmethod") || p.contains(".ime") || p.contains("keyboard")
                || p.contains("systemui") || p.equals("android");
    }

    /**
     * Fire TV handles its app buttons (Netflix, Prime Video...) inside the system, so the press
     * itself never reaches us. Instead we notice the app coming to the front without an OK press
     * just before it (so it came from its remote button) and open the chosen app instead.
     * Apps often show a splash screen and then their main screen; once the user opened an app on
     * purpose, it's left alone until they switch to something else.
     */
    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence cs = event.getPackageName();
        if (cs == null) return;
        String pkg = cs.toString();
        if (isOverlay(pkg)) return;
        if (pkg.equals(foreground)) return;          // another screen inside the same app
        foreground = pkg;
        long now = System.currentTimeMillis();
        boolean onPurpose = now - lastSelectAt < 4000;

        for (String n : NOT_APPS) {
            if (n.equals(pkg)) {
                intended = "";                        // back on the home screen / settings
                return;
            }
        }
        if (onPurpose) {
            intended = pkg;                           // opened from the home screen with OK
            return;
        }
        if (pkg.equals(intended)) return;              // came back to the app they chose

        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (p.getBoolean("learn", false)) {
            p.edit().putBoolean("learn", false).apply();
            Log.i(TAG, "LEARNEDAPP " + pkg);
            launchHome();
            return;
        }
        String target = p.getString("r" + pkg, null);
        if (target == null || target.equals(pkg)) return;
        if (now - lastRedirectAt < 3000) return;
        lastRedirectAt = now;
        intended = target;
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
