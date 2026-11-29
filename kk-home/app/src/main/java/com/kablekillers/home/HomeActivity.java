package com.kablekillers.home;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Kable Killers Home: a TV home screen with the Kable Killers background, Top 25 movie and
 * show rows that open straight into Kable Killers TV, and the TV's apps.
 */
public class HomeActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String[] KK_PACKAGES = {"com.kablekillers.tv", "com.kablekillers.tv.debug"};

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, String> artCache = Collections.synchronizedMap(new HashMap<>());
    private WebView web;
    private boolean isHome;
    private volatile Map<String, ResolveInfo> lastApps;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        isHome = launchedAsHome(getIntent());

        web = new WebView(this);
        web.setBackgroundColor(0xFF03060E);
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        setContentView(web);
        hideSystemBars();

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setTextZoom(100);
        // Lay the page out on a 1920-wide canvas and scale it to fit the TV, whatever its density.
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        web.addJavascriptInterface(new Bridge(), "Home");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !HOST.equals(request.getUrl().getHost());
            }
        });
        web.loadUrl("https://" + HOST + "/assets/index.html");
        web.requestFocus();
    }

    private static boolean launchedAsHome(Intent i) {
        Set<String> cats = i == null ? null : i.getCategories();
        return cats != null && cats.contains(Intent.CATEGORY_HOME);
    }

    private void hideSystemBars() {
        web.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        js("window.onHomeResume && window.onHomeResume()");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (launchedAsHome(intent)) isHome = true;
        // Home pressed while already on the home screen: jump back to the start.
        js("window.goTop && window.goTop()");
    }

    /** Sends remote-control presses straight to the page so navigation never depends on WebView focus. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        String k = null;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP: k = "up"; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: k = "down"; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: k = "left"; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: k = "right"; break;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_BUTTON_A: k = "ok"; break;
            default: break;
        }
        if (k == null) return super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_DOWN) js("window.kkKey && window.kkKey('" + k + "')");
        return true;
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("(window.appBack && window.appBack()) ? 'y' : 'n'", v -> {
            boolean handled = v != null && v.contains("y");
            // As the TV's home screen, Back never leaves it.
            if (!handled && !isHome) finish();
        });
    }

    private void js(String code) {
        main.post(() -> {
            if (web != null) web.evaluateJavascript(code, null);
        });
    }

    // ------------------------------------------------------------------ apps

    private Map<String, ResolveInfo> launchables() {
        PackageManager pm = getPackageManager();
        Map<String, ResolveInfo> out = new LinkedHashMap<>();
        for (String cat : new String[]{Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
            Intent q = new Intent(Intent.ACTION_MAIN).addCategory(cat);
            List<ResolveInfo> list = pm.queryIntentActivities(q, 0);
            for (ResolveInfo ri : list) {
                String pkg = ri.activityInfo.packageName;
                if (pkg.equals(getPackageName()) || out.containsKey(pkg)) continue;
                out.put(pkg, ri);
            }
        }
        return out;
    }

    private String art(String pkg) {
        String cached = artCache.get(pkg);
        if (cached != null) return cached;
        PackageManager pm = getPackageManager();
        Map<String, ResolveInfo> apps = lastApps != null ? lastApps : launchables();
        ResolveInfo ri = apps.get(pkg);
        Drawable d = null;
        boolean banner = true;
        try {
            if (ri != null) d = ri.activityInfo.loadBanner(pm);
            if (d == null) d = pm.getApplicationBanner(pkg);
            if (d == null) {
                banner = false;
                d = ri != null ? ri.loadIcon(pm) : pm.getApplicationIcon(pkg);
            }
        } catch (Exception e) {
            return "";
        }
        if (d == null) return "";
        int w = banner ? 320 : 192;
        int h = banner ? 180 : 192;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        d.setBounds(0, 0, w, h);
        d.draw(c);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
        bmp.recycle();
        String url = (banner ? "B" : "I") + "data:image/png;base64,"
                + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        artCache.put(pkg, url);
        return url;
    }

    private boolean start(Intent i) {
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ page API

    class Bridge {
        @JavascriptInterface
        public String version() {
            return BuildConfig.VERSION_NAME;
        }

        /** Installed apps as [{pkg, label}], Kable Killers TV first. */
        @JavascriptInterface
        public String apps() {
            PackageManager pm = getPackageManager();
            List<JSONObject> list = new ArrayList<>();
            try {
                lastApps = launchables();
                for (Map.Entry<String, ResolveInfo> e : lastApps.entrySet()) {
                    CharSequence label = e.getValue().loadLabel(pm);
                    JSONObject o = new JSONObject();
                    o.put("pkg", e.getKey());
                    o.put("label", label == null ? e.getKey() : label.toString());
                    list.add(o);
                }
            } catch (Exception ignored) {
            }
            Collections.sort(list, (a, b) -> {
                int ra = rank(a.optString("pkg")), rb = rank(b.optString("pkg"));
                if (ra != rb) return Integer.compare(ra, rb);
                return a.optString("label").toLowerCase(Locale.US).compareTo(b.optString("label").toLowerCase(Locale.US));
            });
            JSONArray arr = new JSONArray();
            for (JSONObject o : list) arr.put(o);
            return arr.toString();
        }

        private int rank(String pkg) {
            if (pkg.startsWith("com.kablekillers.tv")) return 0;
            if (pkg.startsWith("com.kablekillers.")) return 1;
            return 2;
        }

        /** Banner (prefix "B") or icon (prefix "I") as a data URL. */
        @JavascriptInterface
        public String appArt(String pkg) {
            return art(pkg);
        }

        @JavascriptInterface
        public boolean launch(String pkg) {
            PackageManager pm = getPackageManager();
            Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (i == null) i = pm.getLaunchIntentForPackage(pkg);
            return i != null && start(i);
        }

        /** Opens a movie ("movie") or show ("series") page in Kable Killers TV. */
        @JavascriptInterface
        public boolean openTitle(String type, String id) {
            Uri uri = Uri.parse("nuvio://meta/" + Uri.encode(type) + "/" + Uri.encode(id));
            for (String pkg : KK_PACKAGES) {
                if (start(new Intent(Intent.ACTION_VIEW, uri).setPackage(pkg))) return true;
            }
            return false;
        }

        @JavascriptInterface
        public boolean hasKableKillers() {
            PackageManager pm = getPackageManager();
            for (String pkg : KK_PACKAGES) {
                try {
                    ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                    if (ai.enabled) return true;
                } catch (PackageManager.NameNotFoundException ignored) {
                }
            }
            return false;
        }

        @JavascriptInterface
        public void openSettings() {
            main.post(() -> {
                if (!start(new Intent(Settings.ACTION_SETTINGS))) start(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            });
        }

        @JavascriptInterface
        public boolean isHome() {
            return isHome;
        }

        /** Network fallback for when the page's own fetch() is blocked. */
        @JavascriptInterface
        public String fetchText(String url) {
            HttpURLConnection hc = null;
            try {
                hc = (HttpURLConnection) new URL(url).openConnection();
                hc.setConnectTimeout(10000);
                hc.setReadTimeout(15000);
                hc.setRequestProperty("User-Agent", "KableKillersHome");
                if (hc.getResponseCode() != 200) return "";
                try (InputStream is = hc.getInputStream()) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
                    return bos.toString("UTF-8");
                }
            } catch (Exception e) {
                return "";
            } finally {
                if (hc != null) hc.disconnect();
            }
        }
    }
}
