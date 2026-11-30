package com.kablekillers.installcheck;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * KK Install Checker: tries to install the latest Kable Killers TV on this device and shows the
 * exact reason when it fails (Fire TV's own installer only says "App not installed").
 * Everything is shown in big text so a customer can take a photo of the screen.
 */
public class MainActivity extends Activity {

    private static final String RELEASES = "https://api.github.com/repos/kablekillers/NuvioTV/releases/latest";
    private static final String TV_PACKAGE = "com.kablekillers.tv";
    private static final String ACTION_STATUS = "com.kablekillers.installcheck.STATUS";

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView result;
    private TextView info;
    private Button checkButton;
    private Button permissionButton;
    private volatile boolean busy;
    private String version = "";
    private String apkName = "";
    private ScrollView scroll;
    private SharedPreferences prefs;
    private boolean receiverOn;

    /**
     * Android's installer reports here. A broadcast always reaches this screen, even while the
     * Fire TV / Google TV install screen is in front of it (the old way started a second, blank
     * copy of the checker, so the reason never showed).
     */
    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { handleStatus(intent); }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(48), dp(28), dp(48), dp(28));
        column.setBackgroundColor(Color.rgb(8, 12, 22));

        TextView title = text("KK Install Checker", 34, Color.WHITE, true);
        column.addView(title);

        TextView help = text("Press the button. If Kable Killers TV can't install, the reason shows below in big letters. "
                + "Take a photo of this screen and send it to Kable Killers.", 18, Color.rgb(190, 200, 215), false);
        help.setPadding(0, dp(6), 0, dp(14));
        column.addView(help);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        checkButton = button("Check & install Kable Killers TV");
        checkButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startCheck(); }
        });
        buttons.addView(checkButton);
        permissionButton = button("Allow installs");
        permissionButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openInstallPermission(); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(20);
        buttons.addView(permissionButton, lp);
        column.addView(buttons);

        result = text("", 26, Color.rgb(255, 214, 102), true);
        result.setPadding(0, dp(18), 0, dp(10));
        column.addView(result);

        info = text("", 17, Color.rgb(210, 218, 230), false);
        info.setTypeface(Typeface.MONOSPACE);
        column.addView(info);

        scroll = new ScrollView(this);
        scroll.addView(column);
        setContentView(scroll);

        prefs = getSharedPreferences("checker", MODE_PRIVATE);
        IntentFilter filter = new IntentFilter(ACTION_STATUS);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(statusReceiver, filter);
        receiverOn = true;

        // Show the last result again (e.g. if the TV closed the checker while installing).
        String last = prefs.getString("last", "");
        if (!last.isEmpty()) result.setText(last);
        lastExtra = prefs.getString("lastExtra", "");

        refreshInfo(null);
        updatePermissionButton();
        checkButton.requestFocus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermissionButton();
    }

    @Override
    protected void onDestroy() {
        if (receiverOn) {
            try { unregisterReceiver(statusReceiver); } catch (Exception ignored) { }
            receiverOn = false;
        }
        super.onDestroy();
    }

    private void handleStatus(Intent intent) {
        if (intent == null || !ACTION_STATUS.equals(intent.getAction())) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                show("Press INSTALL on the next screen…", null);
                try {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(confirm);
                } catch (Exception e) {
                    finish("FAILED: could not open the install screen (" + e + ")");
                }
            }
            return;
        }
        if (status == PackageInstaller.STATUS_SUCCESS) {
            finish("INSTALLED OK: Kable Killers TV " + version + " is now on this device.");
        } else {
            finish("FAILED: " + statusName(status) + "\n" + (message == null ? "(no message)" : message)
                    + hint(status, message));
        }
    }

    private void startCheck() {
        if (busy) return;
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            show("First allow this app to install apps: press \"Allow installs\", turn it on, then come back.", null);
            permissionButton.requestFocus();
            return;
        }
        busy = true;
        checkButton.setEnabled(false);
        lastExtra = "";
        prefs.edit().remove("last").remove("lastExtra").apply();
        show("Finding the latest Kable Killers TV…", null);
        new Thread(new Runnable() {
            @Override public void run() { runCheck(); }
        }).start();
    }

    private void runCheck() {
        File apk = new File(getCacheDir(), "kk-tv.apk");
        try {
            // 1. Which file to get: the one for this device's chip, else the full one.
            JSONObject release = new JSONObject(readUrl(RELEASES));
            version = release.optString("tag_name", "");
            JSONArray assets = release.getJSONArray("assets");
            String chosen = null;
            String universal = null;
            String abi = Build.VERSION.SDK_INT >= 21 && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : Build.CPU_ABI;
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                String name = a.getString("name");
                String url = a.getString("browser_download_url");
                if (!name.endsWith(".apk")) continue;
                if (name.endsWith("-" + abi + ".apk")) { chosen = url; apkName = name; }
                if (!name.matches(".*-(arm64-v8a|armeabi-v7a|x86_64|x86)\\.apk")) universal = url;
            }
            if (chosen == null && universal != null) {
                chosen = universal;
                apkName = Uri.parse(universal).getLastPathSegment();
            }
            if (chosen == null) throw new IllegalStateException("No APK in release " + version);

            // 2. Download it.
            apk.delete();
            download(chosen, apk);

            // 3. Can this device even read the file? (Old Android versions reject some APKs here.)
            PackageInfo parsed = getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
            if (parsed == null) {
                finish("FAILED: this device can't read the Kable Killers TV file (" + apkName + "). "
                        + "Android " + Build.VERSION.RELEASE + " rejected it before installing.");
                return;
            }
            refreshInfo("Downloaded: " + apkName + " (" + mb(apk.length()) + ")\nFile: "
                    + parsed.packageName + " " + parsed.versionName + " (" + parsed.versionCode + ")");

            // Installing needs room for the file plus the unpacked app (roughly 3x the file).
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    android.os.storage.StorageManager sm = getSystemService(android.os.storage.StorageManager.class);
                    long usable = sm.getAllocatableBytes(android.os.storage.StorageManager.UUID_DEFAULT);
                    if (usable < apk.length() * 3) {
                        refreshInfo(lastExtra + "\nWARNING: only " + mb(usable) + " usable; this install needs about "
                                + mb(apk.length() * 3) + ". Free up space if it fails.");
                    }
                } catch (Exception ignored) { }
            }

            // 4. Install it with Android's installer, which reports the exact reason on failure.
            show("Installing… (press INSTALL if Fire TV asks)", null);
            PackageInstaller installer = getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setSize(apk.length());
            int id = installer.createSession(params);
            PackageInstaller.Session session = installer.openSession(id);
            try {
                InputStream in = new FileInputStream(apk);
                OutputStream out = session.openWrite("base.apk", 0, apk.length());
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                session.fsync(out);
                in.close();
                out.close();
                Intent status = new Intent(ACTION_STATUS).setPackage(getPackageName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                PendingIntent pi = PendingIntent.getBroadcast(this, id, status, flags);
                session.commit(pi.getIntentSender());
            } finally {
                session.close();
            }
        } catch (Exception e) {
            finish("FAILED: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private void finish(final String message) {
        main.post(new Runnable() {
            @Override public void run() {
                busy = false;
                checkButton.setEnabled(true);
                result.setText(message);
                prefs.edit().putString("last", message).putString("lastExtra", lastExtra).apply();
                refreshInfo(null);
                // Bring the reason into view and park the remote on the button.
                scroll.post(new Runnable() {
                    @Override public void run() { scroll.smoothScrollTo(0, Math.max(0, result.getTop() - dp(20))); }
                });
                checkButton.requestFocus();
            }
        });
    }

    private void show(final String message, final String extra) {
        main.post(new Runnable() {
            @Override public void run() {
                result.setText(message);
                if (extra != null) info.setText(extra);
            }
        });
    }

    private String lastExtra = "";

    private void refreshInfo(final String extra) {
        if (extra != null) lastExtra = extra;
        main.post(new Runnable() {
            @Override public void run() { info.setText(deviceInfo()); }
        });
    }

    private String deviceInfo() {
        StringBuilder sb = new StringBuilder();
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("Chip: ");
        if (Build.VERSION.SDK_INT >= 21) {
            for (int i = 0; i < Build.SUPPORTED_ABIS.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append(Build.SUPPORTED_ABIS[i]);
            }
        } else sb.append(Build.CPU_ABI);
        sb.append('\n');
        try {
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            long free = fs.getAvailableBytes();
            long total = fs.getTotalBytes();
            sb.append("Storage: ").append(mb(free)).append(" free of ").append(mb(total));
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    android.os.storage.StorageManager sm = getSystemService(android.os.storage.StorageManager.class);
                    long usable = sm.getAllocatableBytes(android.os.storage.StorageManager.UUID_DEFAULT);
                    sb.append(" (apps can use ").append(mb(usable)).append(')');
                } catch (Exception ignored) { }
            }
            sb.append('\n');
        } catch (Exception ignored) { }
        try {
            PackageInfo tv = getPackageManager().getPackageInfo(TV_PACKAGE, 0);
            sb.append("Kable Killers TV on this device: ").append(tv.versionName).append(" (").append(tv.versionCode).append(")\n");
        } catch (PackageManager.NameNotFoundException e) {
            sb.append("Kable Killers TV on this device: not installed\n");
        }
        if (!lastExtra.isEmpty()) sb.append(lastExtra).append('\n');
        sb.append("Checker ").append(versionName());
        return sb.toString();
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private void updatePermissionButton() {
        boolean need = Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls();
        permissionButton.setVisibility(need ? View.VISIBLE : View.GONE);
    }

    private void openInstallPermission() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            show("Open Settings › My Fire TV › Developer options › Install unknown apps, "
                    + "and turn on KK Install Checker.", null);
        }
    }

    /** Plain-English next step for the common failures. */
    private static String hint(int status, String message) {
        String m = message == null ? "" : message.toUpperCase(Locale.US);
        if (m.contains("UPDATE_INCOMPATIBLE") || m.contains("SIGNATURE") || status == PackageInstaller.STATUS_FAILURE_CONFLICT)
            return "\n\nFIX: uninstall the old Kable Killers TV first, then press Check & install again.";
        if (m.contains("VERSION_DOWNGRADE"))
            return "\n\nFIX: a newer copy is already installed. Uninstall it first to put this one on.";
        if (m.contains("INSUFFICIENT_STORAGE") || status == PackageInstaller.STATUS_FAILURE_STORAGE)
            return "\n\nFIX: free up space (uninstall unused apps / clear cache), then try again.";
        if (m.contains("NO_MATCHING_ABIS") || m.contains("OLDER_SDK") || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE)
            return "\n\nThis device's chip or Android version is too old for this build.";
        if (status == PackageInstaller.STATUS_FAILURE_ABORTED)
            return "\n\nThe install screen was closed or Cancel was pressed. Try again and press INSTALL.";
        return "";
    }

    private static String statusName(int status) {
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_ABORTED: return "cancelled";
            case PackageInstaller.STATUS_FAILURE_BLOCKED: return "blocked by the device";
            case PackageInstaller.STATUS_FAILURE_CONFLICT: return "conflicts with the copy already installed";
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE: return "not compatible with this device";
            case PackageInstaller.STATUS_FAILURE_INVALID: return "the file was rejected";
            case PackageInstaller.STATUS_FAILURE_STORAGE: return "not enough storage";
            default: return "install failed (" + status + ")";
        }
    }

    private void download(String url, File to) throws Exception {
        HttpURLConnection c = open(url);
        long total = c.getContentLength();
        InputStream in = c.getInputStream();
        OutputStream out = new FileOutputStream(to);
        byte[] buf = new byte[1 << 16];
        long done = 0;
        long lastShown = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            done += n;
            if (done - lastShown > 2_000_000) {
                lastShown = done;
                show("Downloading " + mb(done) + (total > 0 ? " of " + mb(total) : "") + "…", null);
            }
        }
        out.close();
        in.close();
        c.disconnect();
    }

    private String readUrl(String url) throws Exception {
        HttpURLConnection c = open(url, "application/vnd.github+json");
        InputStream in = c.getInputStream();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bytes.write(buf, 0, n);
        in.close();
        c.disconnect();
        return bytes.toString("UTF-8");
    }

    /** Follows redirects by hand (GitHub downloads redirect to another host). */
    private static HttpURLConnection open(String url) throws Exception {
        return open(url, null);
    }

    /** Headers must be set before getResponseCode() connects, so they're passed in here. */
    private static HttpURLConnection open(String url, String accept) throws Exception {
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(60000);
            c.setRequestProperty("User-Agent", "KK-Install-Checker");
            if (accept != null) c.setRequestProperty("Accept", accept);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String next = c.getHeaderField("Location");
                c.disconnect();
                if (next == null) throw new IllegalStateException("Redirect without address");
                url = new URL(new URL(url), next).toString();
                continue;
            }
            if (code != 200) throw new IllegalStateException("HTTP " + code + " for " + url);
            return c;
        }
        throw new IllegalStateException("Too many redirects");
    }

    private static String mb(long bytes) {
        return String.format(Locale.US, "%.0f MB", bytes / 1048576.0);
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    /** Big TV button with an obvious highlight when the remote is on it. */
    private Button button(String label) {
        final Button b = new Button(this);
        b.setText(label);
        b.setTextSize(20);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setPadding(dp(24), dp(14), dp(24), dp(14));
        b.setFocusable(true);
        final GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(Color.rgb(30, 41, 59));
        bg.setStroke(dp(3), Color.TRANSPARENT);
        b.setBackground(bg);
        b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean hasFocus) {
                bg.setColor(hasFocus ? Color.rgb(37, 99, 235) : Color.rgb(30, 41, 59));
                bg.setStroke(dp(3), hasFocus ? Color.WHITE : Color.TRANSPARENT);
                b.setScaleX(hasFocus ? 1.05f : 1f);
                b.setScaleY(hasFocus ? 1.05f : 1f);
            }
        });
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
