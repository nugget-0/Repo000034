package com.nugget.toolbox;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import android.content.ActivityNotFoundException;
import android.database.Cursor;
import android.provider.OpenableColumns;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

import androidx.webkit.WebViewAssetLoader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;

public class MainActivity extends Activity {
    private static final int FILE_REQ = 1;
    private static final int LOC_REQ = 2;
    private static final int MEDIA_REQ = 3;
    private static final int MC_REQ = 4;
    private static final String MC_PKG = "com.mojang.minecraftpe";
    // Served from a real https origin so crypto, sensors and clipboard count as a secure context.
    private static final String START = "https://appassets.androidplatform.net/assets/index.html";
    // The page auto-updates from here on each launch; new tools arrive without reinstalling.
    private static final String UPDATE_BASE = "https://raw.githubusercontent.com/nugget-0/repo000034/main/app/src/main/assets/";
    // Pages that auto-update; the floating tools window (overlay.html) updates the same way.
    static final String[] PAGES = {"index.html", "overlay.html"};
    private boolean pendingOverlay = false;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private GeolocationPermissions.Callback geoCallback;
    private String geoOrigin;
    private PermissionRequest pendingMedia;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        setContentView(web);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new UpdatablePathHandler(this))
                .build();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);

        web.addJavascriptInterface(new Bridge(), "NuggetApp");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if ("appassets.androidplatform.net".equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    callback.invoke(origin, true, false);
                } else {
                    geoOrigin = origin;
                    geoCallback = callback;
                    requestPermissions(new String[]{
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION}, LOC_REQ);
                }
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                pendingMedia = request;
                boolean wantsCam = false, wantsMic = false;
                for (String r : request.getResources()) {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) wantsCam = true;
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) wantsMic = true;
                }
                java.util.ArrayList<String> need = new java.util.ArrayList<>();
                if (wantsCam && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                    need.add(Manifest.permission.CAMERA);
                if (wantsMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                    need.add(Manifest.permission.RECORD_AUDIO);
                if (need.isEmpty()) grantMedia();
                else requestPermissions(need.toArray(new String[0]), MEDIA_REQ);
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(i, "Choose a file"), FILE_REQ);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(START);

        checkUpdate();
    }

    // Serves the auto-updated page from internal storage if present, else the one bundled in the APK.
    static class UpdatablePathHandler implements WebViewAssetLoader.PathHandler {
        private final WebViewAssetLoader.AssetsPathHandler assets;
        private final File dir;

        UpdatablePathHandler(Context c) {
            assets = new WebViewAssetLoader.AssetsPathHandler(c);
            dir = c.getFilesDir();
        }

        @Override
        public WebResourceResponse handle(String path) {
            if (Arrays.asList(PAGES).contains(path)) {
                File cache = new File(dir, path);
                if (cache.exists()) {
                    try {
                        return new WebResourceResponse("text/html", "utf-8", new FileInputStream(cache));
                    } catch (Exception ignored) {}
                }
            }
            return assets.handle(path);
        }
    }

    // Fetches the newest page in the background; it is shown on the next launch.
    private void checkUpdate() {
        new Thread(() -> {
            for (String page : PAGES) fetchPage(page);
        }).start();
    }

    private void fetchPage(String page) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(UPDATE_BASE + page).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(20000);
                if (c.getResponseCode() == 200) {
                    byte[] data = readAll(c.getInputStream());
                    if (data.length > 1000) {
                        File cache = new File(getFilesDir(), page);
                        byte[] old = cache.exists() ? readAll(new FileInputStream(cache)) : null;
                        if (old == null || !Arrays.equals(old, data)) {
                            File tmp = new File(getFilesDir(), page + ".tmp");
                            FileOutputStream fo = new FileOutputStream(tmp);
                            fo.write(data);
                            fo.close();
                            tmp.renameTo(cache);
                        }
                    }
                }
                c.disconnect();
            } catch (Exception ignored) {}
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        in.close();
        return bos.toByteArray();
    }

    private void grantMedia() {
        if (pendingMedia == null) return;
        pendingMedia.grant(pendingMedia.getResources());
        pendingMedia = null;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code == LOC_REQ && geoCallback != null) {
            boolean ok = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
            geoCallback.invoke(geoOrigin, ok, false);
            geoCallback = null;
        } else if (code == MEDIA_REQ && pendingMedia != null) {
            boolean ok = results.length > 0;
            for (int r : results) if (r != PackageManager.PERMISSION_GRANTED) ok = false;
            if (ok) grantMedia();
            else { pendingMedia.deny(); pendingMedia = null; }
        }
    }

    // ---------- Import to Minecraft ----------
    private void mcResult(boolean ok, String msg) {
        final String js = "window.mcResult&&window.mcResult(" + ok + "," + org.json.JSONObject.quote(msg) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) { String n = c.getString(0); if (n != null) return n; }
        } catch (Exception ignored) {}
        String last = uri.getLastPathSegment();
        return last == null ? "pack.mcaddon" : last.substring(last.lastIndexOf('/') + 1);
    }

    private void importToMinecraft(Uri src) {
        new Thread(() -> {
            try {
                String name = displayName(src).replaceAll("[^A-Za-z0-9._ -]", "_");
                String low = name.toLowerCase();
                if (!(low.endsWith(".mcaddon") || low.endsWith(".mcpack") || low.endsWith(".mcworld") || low.endsWith(".mctemplate"))) {
                    mcResult(false, "That isn't a Minecraft file. Pick a .mcaddon, .mcpack, .mcworld or .mctemplate.");
                    return;
                }
                File dir = new File(getCacheDir(), "mc");
                dir.mkdirs();
                File[] old = dir.listFiles();
                if (old != null) for (File f : old) f.delete();
                File out = new File(dir, name);
                try (InputStream in = getContentResolver().openInputStream(src); OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[64 * 1024]; int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
                Uri shared = FileProvider.getUriForFile(this, getPackageName() + ".files", out);
                runOnUiThread(() -> launchMinecraft(shared, name));
            } catch (Exception e) {
                mcResult(false, "Couldn't read that file: " + e.getMessage());
            }
        }).start();
    }

    private void launchMinecraft(Uri uri, String name) {
        try { getPackageManager().getPackageInfo(MC_PKG, 0); }
        catch (Exception e) { mcResult(false, "Minecraft isn't installed on this device."); return; }

        Intent[] tries = new Intent[3];
        tries[0] = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/octet-stream").setPackage(MC_PKG);
        tries[1] = new Intent(Intent.ACTION_VIEW).setData(uri).setPackage(MC_PKG);
        Intent launch = getPackageManager().getLaunchIntentForPackage(MC_PKG);
        if (launch != null) {
            launch.setAction(Intent.ACTION_VIEW);
            launch.removeCategory(Intent.CATEGORY_LAUNCHER);
            launch.setDataAndType(uri, "application/octet-stream");
            tries[2] = launch;
        }
        for (Intent i : tries) {
            if (i == null) continue;
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            grantUriPermission(MC_PKG, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivity(i);
                mcResult(true, "Sent " + name + " to Minecraft. Look for \"Import started\" at the top of the game.");
                return;
            } catch (ActivityNotFoundException | SecurityException ignored) {}
        }
        mcResult(false, "Minecraft wouldn't accept the file.");
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code == MC_REQ) {
            if (result == RESULT_OK && data != null && data.getData() != null) importToMinecraft(data.getData());
            else mcResult(false, "No file picked.");
            return;
        }
        if (code == FILE_REQ && fileCallback != null) {
            Uri[] picked = null;
            if (result == RESULT_OK && data != null && data.getData() != null) picked = new Uri[]{data.getData()};
            fileCallback.onReceiveValue(picked);
            fileCallback = null;
        }
        super.onActivityResult(code, result, data);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        web.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        web.evaluateJavascript("window.batResume&&batResume()", null);
        if (pendingOverlay) {
            pendingOverlay = false;
            if (Settings.canDrawOverlays(this)) startOverlayNow();
            else overlayResult(false, "Floating tools need \"Display over other apps\". Turn it on for Nugget Toolbox, then tap Start again.");
        }
    }

    // ---------- Floating tools ----------
    private void overlayResult(boolean on, String msg) {
        final String js = "window.ovResult&&window.ovResult(" + on + "," + org.json.JSONObject.quote(msg) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    private void startOverlayNow() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 9);
        try {
            startForegroundService(new Intent(this, OverlayService.class));
            overlayResult(true, "The bubble is on. Switch to any app and tap it.");
        } catch (Exception e) {
            overlayResult(false, "Couldn't start floating tools: " + e.getMessage());
        }
    }

    private class Bridge {
        @JavascriptInterface
        public void copy(String text) {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Nugget Toolbox", text));
        }

        @JavascriptInterface
        public boolean overlayRunning() { return OverlayService.running; }

        @JavascriptInterface
        public void startOverlay() {
            runOnUiThread(() -> {
                if (Settings.canDrawOverlays(MainActivity.this)) { startOverlayNow(); return; }
                pendingOverlay = true;
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                } catch (Exception e) {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
                }
            });
        }

        @JavascriptInterface
        public void stopOverlay() {
            runOnUiThread(() -> {
                stopService(new Intent(MainActivity.this, OverlayService.class));
                overlayResult(false, "Floating tools are off.");
            });
        }

        // ---------- 1000% battery ----------
        @JavascriptInterface
        public boolean batteryServiceOn() { return BatteryService.instance != null; }

        @JavascriptInterface
        public String batteryNow() {
            try {
                return new org.json.JSONObject()
                        .put("text", BatteryService.lastText)
                        .put("info", BatteryService.lastInfo).toString();
            } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public String batteryGet() {
            android.content.SharedPreferences p = getSharedPreferences(BatteryService.PREFS, MODE_PRIVATE);
            try {
                return new org.json.JSONObject()
                        .put("on", p.getBoolean("on", true))
                        .put("x", p.getFloat("x", 12f))
                        .put("y", p.getFloat("y", 0f))
                        .put("size", p.getFloat("size", 13f))
                        .put("color", p.getString("color", "#FFFFFF"))
                        .put("icon", p.getBoolean("icon", true))
                        .put("bold", p.getBoolean("bold", true))
                        .put("hideLandscape", p.getBoolean("hideLandscape", true))
                        .put("zeros", p.getInt("zeros", 3))
                        .put("rows", p.getInt("rows", 1))
                        .put("fit", p.getBoolean("fit", true))
                        .put("netOn", p.getBoolean("netOn", false))
                        .put("netText", p.getString("netText", "10G"))
                        .put("arrows", p.getBoolean("arrows", true))
                        .put("barsOn", p.getBoolean("barsOn", false))
                        .put("bars", p.getInt("bars", 4))
                        .put("barsMax", p.getInt("barsMax", 4))
                        .put("textOn", p.getBoolean("textOn", false))
                        .put("customText", p.getString("customText", "")).toString();
            } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public void batterySet(String json) {
            try {
                org.json.JSONObject o = new org.json.JSONObject(json);
                getSharedPreferences(BatteryService.PREFS, MODE_PRIVATE).edit()
                        .putBoolean("on", o.optBoolean("on", true))
                        .putFloat("x", (float) o.optDouble("x", 12))
                        .putFloat("y", (float) o.optDouble("y", 0))
                        .putFloat("size", (float) o.optDouble("size", 13))
                        .putString("color", o.optString("color", "#FFFFFF"))
                        .putBoolean("icon", o.optBoolean("icon", true))
                        .putBoolean("bold", o.optBoolean("bold", true))
                        .putBoolean("hideLandscape", o.optBoolean("hideLandscape", true))
                        .putInt("zeros", Math.max(0, Math.min(BatteryService.MAX_ZEROS, o.optInt("zeros", 3))))
                        .putInt("rows", Math.max(1, Math.min(20, o.optInt("rows", 1))))
                        .putBoolean("fit", o.optBoolean("fit", true))
                        .putBoolean("netOn", o.optBoolean("netOn", false))
                        .putString("netText", o.optString("netText", "10G"))
                        .putBoolean("arrows", o.optBoolean("arrows", true))
                        .putBoolean("barsOn", o.optBoolean("barsOn", false))
                        .putInt("barsMax", Math.max(1, Math.min(30, o.optInt("barsMax", 4))))
                        .putInt("bars", Math.max(0, Math.min(30, o.optInt("bars", 4))))
                        .putBoolean("textOn", o.optBoolean("textOn", false))
                        .putString("customText", o.optString("customText", ""))
                        .apply();
            } catch (Exception ignored) {}
        }

        /** Every saved status bar setting, for the widgets page. */
        @JavascriptInterface
        public String batteryAll() {
            try {
                return new org.json.JSONObject(getSharedPreferences(BatteryService.PREFS, MODE_PRIVATE).getAll()).toString();
            } catch (Exception e) { return "{}"; }
        }

        /** Saves one widget setting. type is bool, int, float or str. */
        @JavascriptInterface
        public void batteryPut(String key, String type, String value) {
            if (key == null || !key.startsWith("w_")) return;
            android.content.SharedPreferences.Editor e = getSharedPreferences(BatteryService.PREFS, MODE_PRIVATE).edit();
            try {
                switch (type) {
                    case "bool": e.putBoolean(key, "true".equals(value)); break;
                    case "int": e.putInt(key, (int) Math.round(Double.parseDouble(value))); break;
                    case "float": e.putFloat(key, Float.parseFloat(value)); break;
                    default: e.putString(key, value);
                }
                e.apply();
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void batteryOpenAccessibility() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void openAppInfo() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void pickForMinecraft() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try { startActivityForResult(i, MC_REQ); }
                catch (Exception e) { mcResult(false, "Couldn't open the file picker."); }
            });
        }
    }
}
