package com.kablekillers.installer;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.webkit.WebViewAssetLoader;

import com.kablekillers.installer.adb.AdbConnection;
import com.kablekillers.installer.adb.AdbKey;
import com.kablekillers.installer.adb.AdbSync;
import com.kablekillers.installer.adb.TvFinder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String HOME = "https://" + HOST + "/assets/index.html";
    private static final int REQ_PICK_APK = 21;
    private static final int REQ_PICK_FILE = 22;
    private static final int REQ_MIC = 31;

    // Screen recording (TV screen via screenrecord + optional phone mic)
    private static volatile boolean recording;
    private static Uri lastVideo;
    private String pendingRecCb;
    private static String recQuality = "smooth";

    // Kept across screen rotations / activity restarts.
    private static AdbConnection conn;
    private static String connectedTo = "";
    private static final ExecutorService adbExec = Executors.newSingleThreadExecutor();
    private static final ExecutorService ioExec = Executors.newCachedThreadPool();

    private final Handler main = new Handler(Looper.getMainLooper());
    private WebView web;
    private String pickCallback;
    private File sharedApk;
    private String sharedName;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        web.setBackgroundColor(0xFF07090D);
        setContentView(web);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setTextZoom(100);

        web.addJavascriptInterface(new Bridge(), "AndroidApp");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (ActivityNotFoundException ignored) {
                }
                return true;
            }
        });
        web.loadUrl(HOME);
        handleIncoming(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIncoming(intent);
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("(window.appBack && window.appBack()) ? 'y' : 'n'", value -> {
            if (value == null || !value.contains("y")) finish();
        });
    }

    /** An APK opened or shared from another app ("Open with Kable Killers Installer"). */
    private void handleIncoming(Intent intent) {
        if (intent == null) return;
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Object extra = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (extra instanceof Uri) uri = (Uri) extra;
        }
        if (uri == null) return;
        final Uri src = uri;
        final String name = displayName(src, "shared.apk");
        ioExec.execute(() -> {
            try {
                File f = new File(getCacheDir(), "shared.apk");
                copyUri(src, f);
                sharedApk = f;
                sharedName = name;
                event("shared", new JSONObject().put("name", name));
            } catch (Exception e) {
                toast("Couldn't open that file: " + e.getMessage());
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC && pendingRecCb != null) {
            String cb = pendingRecCb;
            pendingRecCb = null;
            boolean ok = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (!ok) toast("Recording without your voice (microphone permission was not allowed).");
            beginRecording(cb, ok);
        }
    }

    private void recEvent(String state, String key, Object value) {
        try {
            JSONObject o = new JSONObject().put("state", state);
            if (key != null) o.put(key, value);
            event("rec", o);
        } catch (Exception ignored) {
        }
    }

    private static final String REC_DIR = "/sdcard";
    private static final String REC_STOP = "/data/local/tmp/kk_rec_stop";
    private static final String REC_SCRIPT = "/data/local/tmp/kk_rec.sh";
    private static final String REC_LOG = "/data/local/tmp/kk_rec.log";
    private static final int REC_MAX_PIECES = 20; // 20 x 3 min = 60 min
    private static volatile boolean recStopRequested;

    /**
     * Records the TV screen in 3-minute pieces (the TV recorder's limit). The recording loop runs
     * on the TV by itself (so a Wi-Fi blip can't cut it short) and the app checks on it; pieces are
     * copied to the phone after Stop so nothing slows the TV down while recording.
     */
    private void beginRecording(String cb, boolean withMic) {
        recording = true;
        recStopRequested = false;
        new Thread(() -> {
            File dir = new File(getCacheDir(), "rec");
            deleteTree(dir);
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File voice = new File(dir, "voice.m4a");
            File merged = new File(dir, "final.mp4");
            android.media.MediaRecorder mic = null;
            boolean answered = false;
            try {
                boolean sharp = "sharp".equals(recQuality);
                String size = sharp ? "1920x1080" : "1280x720";
                long rate = sharp ? 20_000_000L : 12_000_000L;

                // How many 3-minute pieces fit in the TV's free space (pieces stay on the TV until Stop).
                String dfOut = withConn(c -> c.shell("touch " + REC_STOP + "; pkill -INT screenrecord 2>/dev/null; sleep 1; "
                        + "rm -f " + REC_DIR + "/kk_rec_*.mp4 " + REC_STOP + " " + REC_LOG + "; df -k " + REC_DIR + " 2>/dev/null | tail -1"));
                long freeKb = parseFreeKb(dfOut);
                long pieceKb = rate / 8 * 180 / 1024 * 105 / 100;
                int maxPieces = freeKb > 0 ? (int) Math.max(1, Math.min(REC_MAX_PIECES, (freeKb * 85 / 100) / pieceKb)) : 6;

                String script = "STOP=" + REC_STOP + "\n"
                        + "i=0\n"
                        + "while [ ! -f $STOP ] && [ $i -lt " + maxPieces + " ]; do\n"
                        + "  echo \"SEG $i $(cut -d' ' -f1 /proc/uptime)\"\n"
                        + "  F=" + REC_DIR + "/kk_rec_$i.mp4\n"
                        + "  screenrecord --size " + size + " --bit-rate " + rate + " --time-limit 180 $F\n"
                        + "  [ -s $F ] || screenrecord --bit-rate " + rate + " --time-limit 180 $F\n"
                        + "  [ -s $F ] || break\n"
                        + "  i=$((i+1))\n"
                        + "done\n"
                        + "echo \"END $(cut -d' ' -f1 /proc/uptime)\"\n";
                File sf = new File(dir, "kk_rec.sh");
                try (OutputStream os = new FileOutputStream(sf)) {
                    os.write(script.getBytes("UTF-8"));
                }
                withConn(c -> {
                    AdbSync.push(c, sf, REC_SCRIPT, null);
                    return null;
                });

                if (withMic) {
                    try {
                        mic = RecordingTools.startMic(voice);
                    } catch (Exception e) {
                        mic = null;
                        toast("Couldn't use the microphone, so this recording has no voice.");
                    }
                }
                // Start the loop detached from this ADB session so it keeps running on its own.
                withConn(c -> c.shell("cd /data/local/tmp; if command -v setsid >/dev/null 2>&1; then "
                        + "setsid nohup sh " + REC_SCRIPT + " > " + REC_LOG + " 2>&1 < /dev/null & "
                        + "else nohup sh " + REC_SCRIPT + " > " + REC_LOG + " 2>&1 < /dev/null & fi; echo started"));
                done(cb, new JSONObject().put("voice", mic != null).put("limit", maxPieces * 180));
                answered = true;
                recEvent("recording", "voice", mic != null);

                // Watch the TV's log until the loop says END (after Stop, a time limit or full storage).
                List<Double> starts = new ArrayList<>();
                double end = -1;
                String extra = "";
                long stopAt = 0;
                int failures = 0;
                while (end < 0) {
                    Thread.sleep(1500);
                    if (recStopRequested && stopAt == 0) stopAt = System.currentTimeMillis();
                    if (stopAt > 0 && System.currentTimeMillis() - stopAt > 30000) break; // TV never finished; use what we have
                    String log;
                    try {
                        log = withConn(c -> c.shell("cat " + REC_LOG + " 2>/dev/null"));
                        failures = 0;
                    } catch (IOException e) {
                        if (++failures > 40) throw new IOException("Lost the connection to the TV during recording.", e);
                        continue;
                    }
                    starts.clear();
                    StringBuilder other = new StringBuilder();
                    for (String line : log.split("\n")) {
                        line = line.trim();
                        if (line.startsWith("SEG ")) {
                            String[] p = line.split("\\s+");
                            if (p.length >= 3) starts.add(Double.parseDouble(p[2]));
                        } else if (line.startsWith("END ")) {
                            end = Double.parseDouble(line.split("\\s+")[1]);
                        } else if (!line.isEmpty() && other.length() < 500) {
                            other.append(line).append('\n');
                        }
                    }
                    extra = other.toString();
                }
                RecordingTools.stopMic(mic);
                mic = null;
                recording = false;

                // Copy the pieces off the TV, deleting each one there once it's on the phone.
                List<File> pieces = new ArrayList<>();
                List<Long> offsets = new ArrayList<>();
                for (int i = 0; i < starts.size(); i++) {
                    recEvent("saving", "detail", "Copying piece " + (i + 1) + " of " + starts.size() + " from the TV…");
                    File f = new File(dir, "piece_" + i + ".mp4");
                    final int idx = i;
                    for (int attempt = 0; attempt < 3 && f.length() < 1000; attempt++) {
                        try {
                            withConn(c -> {
                                AdbSync.pull(c, REC_DIR + "/kk_rec_" + idx + ".mp4", f);
                                return null;
                            });
                        } catch (IOException ignored) {
                        }
                    }
                    try {
                        withConn(c -> c.shell("rm -f " + REC_DIR + "/kk_rec_" + idx + ".mp4"));
                    } catch (IOException ignored) {
                    }
                    if (f.length() < 1000) continue;
                    pieces.add(f);
                    offsets.add((long) ((starts.get(i) - starts.get(0)) * 1_000_000L));
                }
                if (pieces.isEmpty()) {
                    String why = extra.trim();
                    throw new IOException(why.isEmpty() ? "The TV didn't save a recording." : "The TV couldn't record: " + why);
                }
                recEvent("saving", "detail", "Putting the video together" + (voice.length() > 0 ? " with your voice…" : "…"));
                long totalUs = end > 0 ? (long) ((end - starts.get(0)) * 1_000_000L) : 0;
                RecordingTools.mux(pieces, offsets, voice.length() > 0 ? voice : null, totalUs, merged);
                String name = "KK-HowTo-" + new SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(new Date()) + ".mp4";
                String[] where = new String[1];
                lastVideo = RecordingTools.saveToMovies(this, merged, name, where);
                event("rec", new JSONObject().put("state", "saved").put("where", where[0]).put("share", lastVideo != null));
            } catch (Exception e) {
                RecordingTools.stopMic(mic);
                recording = false;
                if (!answered) fail(cb, e);
                recEvent("error", "message", e.getMessage() == null ? e.toString() : e.getMessage());
            } finally {
                deleteTree(dir);
                adbExec.execute(() -> {
                    try {
                        withConn(cc -> cc.shell("touch " + REC_STOP + "; pkill -INT screenrecord 2>/dev/null; "
                                + "rm -f " + REC_DIR + "/kk_rec_*.mp4 " + REC_SCRIPT + " " + REC_LOG));
                    } catch (Exception ignored) {
                    }
                });
            }
        }, "kk-record").start();
    }

    /** Free space in KB from `df -k` (toybox) or the older "X available" style. */
    static long parseFreeKb(String df) {
        if (df == null) return -1;
        String line = df.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("([0-9.]+)([KMG])\\s+available", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(line);
        if (m.find()) {
            double v = Double.parseDouble(m.group(1));
            char u = Character.toUpperCase(m.group(2).charAt(0));
            return (long) (u == 'G' ? v * 1024 * 1024 : u == 'M' ? v * 1024 : v);
        }
        String[] p = line.split("\\s+");
        if (p.length >= 4) {
            try {
                return Long.parseLong(p[3]);
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        final String cb = pickCallback;
        pickCallback = null;
        if (cb == null) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            fail(cb, "cancelled");
            return;
        }
        final Uri uri = data.getData();
        final String name = displayName(uri, requestCode == REQ_PICK_APK ? "app.apk" : "file");
        ioExec.execute(() -> {
            try {
                File f = new File(getCacheDir(), requestCode == REQ_PICK_APK ? "picked.apk" : "picked.bin");
                copyUri(uri, f);
                if (requestCode == REQ_PICK_APK || name.toLowerCase().matches(".*\\.(apk|apks|xapk|apkm)$")) {
                    // An APK always gets installed, even from "Send file to TV".
                    runInstall(cb, f, name);
                } else {
                    final String remote = "/sdcard/Download/" + name.replace("'", "");
                    adbExec.execute(() -> {
                        try {
                            withConn(c -> { AdbSync.push(c, f, remote, (d, t) -> progress(cb, "Copying", d, t)); return null; });
                            done(cb, remote);
                        } catch (Exception e) {
                            fail(cb, e);
                        }
                    });
                }
            } catch (Exception e) {
                fail(cb, e);
            }
        });
    }

    // ------------------------------------------------------------------ helpers

    // Last TV connected to, so a dropped link (phone app in the background, Wi-Fi power
    // saving) can be re-opened silently. The TV already trusts this phone's key.
    private static String lastHost;
    private static int lastPort = 5555;

    private interface Op<T> {
        T run(AdbConnection c) throws IOException;
    }

    private AdbConnection openConn(String host, int port) throws IOException {
        AdbKey key = AdbKey.loadOrCreate(new File(getFilesDir(), "adb"));
        String keyName = "KableKillersInstaller@" + Build.MODEL.replace(' ', '_');
        return AdbConnection.connect(host, port, key, keyName, () -> event("allowPrompt", new JSONObject()));
    }

    /** The live connection, reconnecting first if it dropped. Runs on the ADB thread. */
    private AdbConnection need() throws IOException {
        if (conn != null && conn.isOpen()) return conn;
        if (lastHost == null) throw new IOException("Not connected to a TV. Tap a device first.");
        return reconnect();
    }

    private AdbConnection reconnect() throws IOException {
        if (conn != null && conn.isOpen()) return conn;
        String target = lastHost + ":" + lastPort;
        connEvent("reconnecting", target);
        try {
            if (conn != null) conn.close();
            conn = openConn(lastHost, lastPort);
            connectedTo = target;
            connEvent("connected", target);
            return conn;
        } catch (IOException e) {
            conn = null;
            connEvent("lost", target);
            throw new IOException("Lost the connection to the TV and couldn't reconnect. "
                    + "Make sure it's on and on the same Wi-Fi, then tap it in Devices.", e);
        }
    }

    /** Runs an ADB job; if the link turns out to be dead, reconnects once and tries again. */
    private <T> T withConn(Op<T> op) throws IOException {
        AdbConnection c = need();
        try {
            return op.run(c);
        } catch (IOException e) {
            if (c.isOpen() || lastHost == null) throw e; // a real error, not a dropped link
            return op.run(reconnect());
        }
    }

    private void connEvent(String state, String target) {
        try {
            event("conn", new JSONObject().put("state", state).put("target", target));
        } catch (Exception ignored) {
        }
    }

    // Keep-alive: a tiny command every 25 s while the app is open stops Wi-Fi power saving
    // from silently killing the link, and spots a dead link quickly after coming back.
    private final java.util.concurrent.atomic.AtomicBoolean beatQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            beat();
            main.postDelayed(this, 25000);
        }
    };

    private void beat() {
        if (lastHost == null || !beatQueued.compareAndSet(false, true)) return;
        adbExec.execute(() -> {
            try {
                withConn(c -> c.shell("echo kk"));
            } catch (Exception ignored) {
            } finally {
                beatQueued.set(false);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        main.removeCallbacks(heartbeat);
        main.post(heartbeat); // check (and fix) the connection right away, then every 25 s
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(heartbeat);
    }

    private static File lastApk;
    private static String lastName = "";

    private void runInstall(String cb, File apk, String name) {
        lastApk = apk;
        lastName = name;
        adbExec.execute(() -> {
            try {
                String out = withConn(c -> AdbSync.install(c, apk, (d, t) -> progress(cb, "Sending " + name + " to TV", d, t)));
                done(cb, out);
            } catch (Exception e) {
                fail(cb, e);
            }
        });
    }

    private void download(String url, File dest, String cb, String label) throws IOException {
        URL u = new URL(url);
        HttpURLConnection hc = null;
        for (int i = 0; i < 8; i++) {
            hc = (HttpURLConnection) u.openConnection();
            hc.setInstanceFollowRedirects(false);
            hc.setConnectTimeout(15000);
            hc.setReadTimeout(30000);
            hc.setRequestProperty("User-Agent", "KableKillersInstaller");
            int code = hc.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = hc.getHeaderField("Location");
                hc.disconnect();
                if (loc == null) throw new IOException("Bad redirect");
                u = new URL(u, loc);
                continue;
            }
            if (code != 200) throw new IOException("Download failed (HTTP " + code + ")");
            break;
        }
        long total = hc.getContentLengthLong();
        try (InputStream is = hc.getInputStream(); OutputStream os = new FileOutputStream(dest)) {
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            long lastTick = 0;
            int n;
            while ((n = is.read(buf)) != -1) {
                os.write(buf, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                if (cb != null && now - lastTick > 250) {
                    lastTick = now;
                    progress(cb, label, done, total);
                }
            }
        } finally {
            hc.disconnect();
        }
    }

    private String fetchText(String url) throws IOException {
        File tmp = File.createTempFile("fetch", ".txt", getCacheDir());
        try {
            download(url, tmp, null, null);
            return new String(Files.readAllBytes(tmp.toPath()), "UTF-8");
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private void copyUri(Uri uri, File dest) throws IOException {
        try (InputStream is = getContentResolver().openInputStream(uri);
             OutputStream os = new FileOutputStream(dest)) {
            if (is == null) throw new IOException("File not readable");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = is.read(buf)) != -1) os.write(buf, 0, n);
        }
    }

    private String displayName(Uri uri, String fallback) {
        String name = null;
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Exception ignored) {
        }
        if (name == null) name = uri.getLastPathSegment();
        if (name == null || name.isEmpty()) name = fallback;
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private static String localIPv4() {
        try {
            String fallback = null;
            for (Enumeration<NetworkInterface> e = NetworkInterface.getNetworkInterfaces(); e.hasMoreElements(); ) {
                NetworkInterface ni = e.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        if (ni.getName().startsWith("wlan")) return a.getHostAddress();
                        if (fallback == null) fallback = a.getHostAddress();
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ JS plumbing

    private void js(String code) {
        main.post(() -> web.evaluateJavascript(code, null));
    }

    private void done(String cb, Object result) {
        js("window.kkCb(" + JSONObject.quote(cb) + ",true," + jsonValue(result) + ")");
    }

    private void fail(String cb, Object err) {
        String msg = err instanceof Throwable
                ? (((Throwable) err).getMessage() != null ? ((Throwable) err).getMessage() : err.toString())
                : String.valueOf(err);
        js("window.kkCb(" + JSONObject.quote(cb) + ",false," + JSONObject.quote(msg) + ")");
    }

    private void progress(String cb, String label, long doneBytes, long total) {
        try {
            event("progress", new JSONObject().put("cb", cb).put("label", label)
                    .put("done", doneBytes).put("total", total));
        } catch (Exception ignored) {
        }
    }

    private void event(String type, JSONObject data) {
        js("window.kkEvent && window.kkEvent(" + JSONObject.quote(type) + "," + data + ")");
    }

    private static String jsonValue(Object o) {
        if (o == null) return "null";
        if (o instanceof JSONObject || o instanceof JSONArray) return o.toString();
        if (o instanceof Boolean || o instanceof Number) return String.valueOf(o);
        return JSONObject.quote(String.valueOf(o));
    }

    private void toast(String msg) {
        main.post(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }

    // ------------------------------------------------------------------ the page's API

    /** Methods the page can call as window.AndroidApp.* — results come back through window.kkCb. */
    class Bridge {
        @JavascriptInterface
        public String version() {
            return BuildConfig.VERSION_NAME;
        }

        @JavascriptInterface
        public String connectedTo() {
            return conn != null && conn.isOpen() ? connectedTo : "";
        }

        @JavascriptInterface
        public String localIp() {
            String ip = localIPv4();
            return ip == null ? "" : ip;
        }

        @JavascriptInterface
        public void connect(String cb, String host, int port) {
            adbExec.execute(() -> {
                try {
                    if (conn != null) conn.close();
                    conn = null;
                    lastHost = null;
                    conn = openConn(host, port);
                    lastHost = host;
                    lastPort = port;
                    connectedTo = host + ":" + port;
                    JSONObject info = new JSONObject();
                    info.put("target", connectedTo);
                    info.put("banner", conn.banner());
                    String props = conn.shell("getprop ro.product.manufacturer; getprop ro.product.model; "
                            + "getprop ro.build.version.release; getprop ro.build.version.sdk");
                    String[] p = props.trim().split("\n");
                    info.put("manufacturer", p.length > 0 ? p[0].trim() : "");
                    info.put("model", p.length > 1 ? p[1].trim() : "");
                    info.put("android", p.length > 2 ? p[2].trim() : "");
                    info.put("sdk", p.length > 3 ? p[3].trim() : "");
                    done(cb, info);
                } catch (Exception e) {
                    fail(cb, e);
                }
            });
        }

        @JavascriptInterface
        public void disconnect() {
            lastHost = null;
            adbExec.execute(() -> {
                if (conn != null) conn.close();
                conn = null;
                connectedTo = "";
            });
        }

        @JavascriptInterface
        public void shell(String cb, String command) {
            adbExec.execute(() -> {
                try {
                    done(cb, withConn(c -> c.shell(command)));
                } catch (Exception e) {
                    fail(cb, e);
                }
            });
        }

        /** Quick fire-and-forget command (remote control buttons). */
        @JavascriptInterface
        public void key(String command) {
            adbExec.execute(() -> {
                try {
                    withConn(c -> c.shell(command));
                } catch (Exception e) {
                    toast(e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void installUrl(String cb, String url, String name) {
            ioExec.execute(() -> {
                try {
                    File f = new File(getCacheDir(), "download.apk");
                    download(url, f, cb, "Downloading " + name);
                    runInstall(cb, f, name);
                } catch (Exception e) {
                    fail(cb, e);
                }
            });
        }

        /** Installs the last APK again (after removing an old copy that was in the way). */
        @JavascriptInterface
        public void retryLast(String cb) {
            if (lastApk == null || !lastApk.exists()) {
                fail(cb, "Please start the install again.");
                return;
            }
            runInstall(cb, lastApk, lastName);
        }

        /** Installs this same app on the TV (it hosts the remote-button remapping there). */
        @JavascriptInterface
        public void installSelfOnTv(String cb) {
            File apk = new File(getApplicationInfo().sourceDir);
            runInstall(cb, apk, "KK remote helper");
        }

        /** Starts recording the TV screen, with the phone's mic if withMic (asks permission first). */
        @JavascriptInterface
        public void startRecord(String cb, boolean withMic, String quality) {
            recQuality = quality == null ? "smooth" : quality;
            main.post(() -> {
                if (recording) {
                    fail(cb, "Already recording.");
                    return;
                }
                if (withMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingRecCb = cb;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                    return;
                }
                beginRecording(cb, withMic);
            });
        }

        @JavascriptInterface
        public void stopRecord() {
            adbExec.execute(() -> {
                try {
                    recStopRequested = true;
                    withConn(c -> c.shell("touch " + REC_STOP + "; pkill -INT screenrecord 2>/dev/null || kill -2 $(pidof screenrecord) 2>/dev/null; echo"));
                } catch (Exception e) {
                    toast(e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public boolean isRecording() {
            return recording;
        }

        @JavascriptInterface
        public void shareVideo() {
            if (lastVideo == null) return;
            main.post(() -> {
                Intent i = new Intent(Intent.ACTION_SEND).setType("video/mp4")
                        .putExtra(Intent.EXTRA_STREAM, lastVideo)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivity(Intent.createChooser(i, "Share video"));
                } catch (ActivityNotFoundException ignored) {
                }
            });
        }

        @JavascriptInterface
        public void playVideo() {
            if (lastVideo == null) return;
            main.post(() -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(lastVideo, "video/mp4")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                } catch (ActivityNotFoundException ignored) {
                }
            });
        }

        /** Copies a file bundled in this app (e.g. the Kable Killers wallpaper) onto the TV. */
        @JavascriptInterface
        public void pushAsset(String cb, String asset, String remotePath) {
            adbExec.execute(() -> {
                try {
                    File f = new File(getCacheDir(), "asset_" + asset.replaceAll("[^A-Za-z0-9._-]", "_"));
                    try (InputStream is = getAssets().open(asset); OutputStream os = new FileOutputStream(f)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = is.read(buf)) != -1) os.write(buf, 0, n);
                    }
                    withConn(c -> {
                        AdbSync.push(c, f, remotePath, null);
                        // Let galleries / file pickers on the TV see it.
                        c.shell("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d 'file://" + remotePath + "' >/dev/null 2>&1");
                        return null;
                    });
                    done(cb, remotePath);
                } catch (Exception e) {
                    fail(cb, e);
                }
            });
        }

        @JavascriptInterface
        public void pickAndInstall(String cb) {
            main.post(() -> pick(cb, REQ_PICK_APK));
        }

        @JavascriptInterface
        public void pickAndPush(String cb) {
            main.post(() -> pick(cb, REQ_PICK_FILE));
        }

        @JavascriptInterface
        public String sharedName() {
            return sharedApk != null ? sharedName : "";
        }

        @JavascriptInterface
        public void installShared(String cb) {
            if (sharedApk == null) {
                fail(cb, "No shared APK");
                return;
            }
            File f = sharedApk;
            String n = sharedName;
            sharedApk = null;
            runInstall(cb, f, n);
        }

        @JavascriptInterface
        public void screenshot(String cb) {
            adbExec.execute(() -> {
                try {
                    String remote = "/data/local/tmp/kk_shot.png";
                    File f = new File(getCacheDir(), "shot.png");
                    withConn(c -> {
                        c.shell("screencap -p " + remote);
                        AdbSync.pull(c, remote, f);
                        c.shell("rm -f " + remote);
                        return null;
                    });
                    byte[] png = Files.readAllBytes(f.toPath());
                    if (png.length < 100) throw new IOException("The TV didn't give a screenshot (some apps block it).");
                    done(cb, "data:image/png;base64," + Base64.getEncoder().encodeToString(png));
                } catch (Exception e) {
                    fail(cb, e);
                }
            });
        }

        @JavascriptInterface
        public void fetch(String cb, String url) {
            ioExec.execute(() -> {
                try {
                    done(cb, fetchText(url));
                } catch (Exception e) {
                    fail(cb, e);
                }
            });
        }

        /** Finds TVs on this Wi-Fi (SSDP broadcast + ADB port scan of the whole subnet). */
        @JavascriptInterface
        public void scan(String cb) {
            ioExec.execute(() -> {
                TvFinder.Net net = TvFinder.wifi();
                if (net == null) {
                    fail(cb, "Connect this phone to Wi-Fi first.");
                    return;
                }
                try {
                    JSONArray out = new JSONArray();
                    for (TvFinder.Tv tv : TvFinder.find(net)) {
                        out.put(new JSONObject().put("ip", tv.ip).put("adb", tv.adb)
                                .put("name", tv.name).put("maker", tv.maker).put("model", tv.model));
                    }
                    done(cb, out);
                } catch (Exception e) {
                    fail(cb, e);
                }
            });
        }

        /** Re-checks one address (used by "Check again"). */
        @JavascriptInterface
        public void probe(String cb, String host, int port) {
            ioExec.execute(() -> {
                try (Socket sk = new Socket()) {
                    sk.connect(new InetSocketAddress(host, port), 3000);
                    done(cb, true);
                } catch (IOException e) {
                    done(cb, false);
                }
            });
        }

        @JavascriptInterface
        public void openUrl(String url) {
            main.post(() -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (ActivityNotFoundException ignored) {
                }
            });
        }
    }

    private void pick(String cb, int req) {
        pickCallback = cb;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        // Show the phone's full storage (not just the Downloads index) so files in
        // sub-folders like Download/Kable-Killers-TV-Test-APKs can be picked.
        i.putExtra("android.provider.extra.SHOW_ADVANCED", true);
        i.putExtra("android.content.extra.SHOW_ADVANCED", true);
        i.putExtra("android.content.extra.FANCY", true);
        if (req == REQ_PICK_APK) {
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/vnd.android.package-archive", "application/octet-stream", "application/zip"});
        }
        try {
            startActivityForResult(i, req);
        } catch (ActivityNotFoundException e) {
            pickCallback = null;
            fail(cb, "No file picker on this phone");
        }
    }
}
