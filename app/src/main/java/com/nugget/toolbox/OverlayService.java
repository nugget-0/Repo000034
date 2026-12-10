package com.nugget.toolbox;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

/**
 * Floating tools: a draggable bubble that opens a small tool window (overlay.html)
 * on top of any app, plus an optional crosshair. Needs "Display over other apps".
 */
public class OverlayService extends Service {
    static final String ACTION_STOP = "com.nugget.toolbox.OVERLAY_STOP";
    static volatile boolean running = false;

    private static final String CHANNEL = "floating";
    private static final String PAGE = "https://appassets.androidplatform.net/assets/overlay.html";

    private WindowManager wm;
    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private ImageView bubble;
    private WindowManager.LayoutParams bp;

    private PanelLayout panel;
    private WindowManager.LayoutParams pp;
    private WebView web;
    private boolean panelShown = false;

    private CrosshairView cross;
    private WindowManager.LayoutParams cp;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        prefs = getSharedPreferences("overlay", MODE_PRIVATE);
        startInForeground();
        makeBubble();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        removeSafe(bubble);
        if (panelShown) removeSafe(panel);
        removeSafe(cross);
        if (web != null) { web.destroy(); web = null; }
        super.onDestroy();
    }

    private void removeSafe(View v) {
        if (v == null || !v.isAttachedToWindow()) return;
        try { wm.removeView(v); } catch (Exception ignored) {}
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private int screenW() { return getResources().getDisplayMetrics().widthPixels; }
    private int screenH() { return getResources().getDisplayMetrics().heightPixels; }

    // ---------- notification ----------
    private void startInForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Floating tools", NotificationManager.IMPORTANCE_MIN));
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, OverlayService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 2,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setContentTitle("Floating tools are on")
                .setContentText("Tap the bubble to open them. Tap Stop to remove it.")
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(7, n);
    }

    private WindowManager.LayoutParams baseParams(int w, int h, int flags) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(w, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        return p;
    }

    // ---------- bubble ----------
    private void makeBubble() {
        bubble = new ImageView(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xFFFFC61A);
        bg.setStroke(dp(2), 0xFF141414);
        bubble.setBackground(bg);
        bubble.setImageResource(R.drawable.ic_launcher_foreground);
        bubble.setScaleType(ImageView.ScaleType.FIT_CENTER);
        bubble.setElevation(dp(6));
        bubble.setAlpha(0.92f);

        int size = dp(54);
        bp = baseParams(size, size, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
        bp.x = prefs.getInt("bx", screenW() - size);
        bp.y = prefs.getInt("by", screenH() / 3);
        clampBubble();

        bubble.setOnTouchListener(new View.OnTouchListener() {
            float sx, sy; int ox, oy; boolean moved;
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        sx = e.getRawX(); sy = e.getRawY(); ox = bp.x; oy = bp.y; moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - sx, dy = e.getRawY() - sy;
                        if (!moved && Math.hypot(dx, dy) < dp(8)) return true;
                        moved = true;
                        bp.x = ox + (int) dx; bp.y = oy + (int) dy;
                        update(bubble, bp);
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (moved) {
                            // Snap to the nearest side so it stays out of the way.
                            bp.x = (bp.x + bp.width / 2 < screenW() / 2) ? 0 : screenW() - bp.width;
                            clampBubble();
                            update(bubble, bp);
                            prefs.edit().putInt("bx", bp.x).putInt("by", bp.y).apply();
                        } else {
                            togglePanel();
                        }
                        return true;
                }
                return false;
            }
        });
        wm.addView(bubble, bp);
    }

    private void clampBubble() {
        bp.x = Math.max(0, Math.min(bp.x, screenW() - bp.width));
        bp.y = Math.max(0, Math.min(bp.y, screenH() - bp.height));
    }

    private void update(View v, WindowManager.LayoutParams p) {
        if (v != null && v.isAttachedToWindow()) {
            try { wm.updateViewLayout(v, p); } catch (Exception ignored) {}
        }
    }

    // ---------- panel ----------
    private void togglePanel() {
        if (panelShown) hidePanel(); else showPanel();
    }

    private void showPanel() {
        if (panel == null) makePanel();
        clampPanel();
        setPanelFocus(false);
        wm.addView(panel, pp);
        panelShown = true;
        bubble.setVisibility(View.GONE);
        if (web != null) web.evaluateJavascript("window.onShown&&onShown()", null);
    }

    private void hidePanel() {
        if (!panelShown) return;
        removeSafe(panel);
        panelShown = false;
        bubble.setVisibility(View.VISIBLE);
        update(bubble, bp);
    }

    private void clampPanel() {
        pp.width = Math.max(dp(220), Math.min(pp.width, screenW()));
        pp.height = Math.max(dp(200), Math.min(pp.height, screenH()));
        pp.x = Math.max(0, Math.min(pp.x, screenW() - pp.width));
        pp.y = Math.max(0, Math.min(pp.y, screenH() - pp.height));
    }

    private void savePanel() {
        prefs.edit().putInt("px", pp.x).putInt("py", pp.y).putInt("pw", pp.width).putInt("ph", pp.height).apply();
    }

    private void setPanelFocus(boolean focus) {
        int f = pp.flags;
        if (focus) f &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        else f |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        if (f != pp.flags) {
            pp.flags = f;
            if (panelShown) update(panel, pp);
        }
    }

    /** Takes keyboard focus when touched, and gives it back to the app underneath when you touch outside. */
    private class PanelLayout extends LinearLayout {
        PanelLayout(Context c) { super(c); }

        @Override
        public boolean dispatchTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_OUTSIDE) { setPanelFocus(false); return false; }
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) setPanelFocus(true);
            return super.dispatchTouchEvent(e);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent e) {
            if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (e.getAction() == KeyEvent.ACTION_UP) setPanelFocus(false);
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
    }

    private TextView headerButton(String label) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(0xFFFFC61A);
        b.setTextSize(18);
        b.setGravity(Gravity.CENTER);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.MATCH_PARENT));
        return b;
    }

    private void makePanel() {
        int w = Math.min(dp(300), screenW() - dp(16));
        int h = Math.min(dp(420), screenH() - dp(80));
        pp = baseParams(prefs.getInt("pw", w), prefs.getInt("ph", h),
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
        pp.x = prefs.getInt("px", (screenW() - w) / 2);
        pp.y = prefs.getInt("py", dp(60));
        pp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
        pp.alpha = prefs.getFloat("alpha", 1f);

        panel = new PanelLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF141414);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(2), 0xFFFFC61A);
        panel.setBackground(bg);
        panel.setClipToOutline(true);
        panel.setElevation(dp(8));

        // Header: drag to move, buttons to shrink or close.
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setPadding(dp(12), 0, dp(4), 0);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("⠿  Nugget tools");
        title.setTextColor(0xFFFFC61A);
        title.setTextSize(14);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
        title.setGravity(Gravity.CENTER_VERTICAL);
        TextView min = headerButton("–");
        TextView close = headerButton("✕");
        head.addView(title);
        head.addView(min);
        head.addView(close);
        panel.addView(head, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));

        min.setOnClickListener(v -> hidePanel());
        close.setOnClickListener(v -> stopSelf());
        title.setOnTouchListener(new View.OnTouchListener() {
            float sx, sy; int ox, oy;
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        sx = e.getRawX(); sy = e.getRawY(); ox = pp.x; oy = pp.y; return true;
                    case MotionEvent.ACTION_MOVE:
                        pp.x = ox + (int) (e.getRawX() - sx); pp.y = oy + (int) (e.getRawY() - sy);
                        update(panel, pp); return true;
                    case MotionEvent.ACTION_UP:
                        clampPanel(); update(panel, pp); savePanel(); return true;
                }
                return false;
            }
        });

        // Body: the tool page, with a resize grip in the corner.
        FrameLayout body = new FrameLayout(this);
        web = makeWebView();
        body.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView grip = new TextView(this);
        grip.setText("◢");
        grip.setTextColor(0xFFFFC61A);
        grip.setTextSize(18);
        grip.setGravity(Gravity.BOTTOM | Gravity.END);
        grip.setPadding(0, 0, dp(3), 0);
        FrameLayout.LayoutParams gl = new FrameLayout.LayoutParams(dp(34), dp(34), Gravity.BOTTOM | Gravity.END);
        body.addView(grip, gl);
        grip.setOnTouchListener(new View.OnTouchListener() {
            float sx, sy; int ow, oh;
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        sx = e.getRawX(); sy = e.getRawY(); ow = pp.width; oh = pp.height; return true;
                    case MotionEvent.ACTION_MOVE:
                        pp.width = Math.max(dp(220), ow + (int) (e.getRawX() - sx));
                        pp.height = Math.max(dp(200), oh + (int) (e.getRawY() - sy));
                        update(panel, pp); return true;
                    case MotionEvent.ACTION_UP:
                        clampPanel(); update(panel, pp); savePanel(); return true;
                }
                return false;
            }
        });
        panel.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
    }

    private WebView makeWebView() {
        WebView v = new WebView(this);
        v.setBackgroundColor(0xFF141414);
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new MainActivity.UpdatablePathHandler(this))
                .build();
        WebSettings s = v.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        v.addJavascriptInterface(new Bridge(), "NuggetOverlay");
        v.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !"appassets.androidplatform.net".equals(request.getUrl().getHost());
            }
        });
        v.loadUrl(PAGE);
        return v;
    }

    // ---------- crosshair ----------
    private void setCrosshair(String json) {
        if (json == null || json.isEmpty()) { removeSafe(cross); cross = null; return; }
        try {
            JSONObject o = new JSONObject(json);
            if (cross == null) cross = new CrosshairView(this);
            cross.style = o.optString("style", "cross");
            cross.color = Color.parseColor(o.optString("color", "#00ff66"));
            cross.size = dp((float) o.optDouble("size", 14));
            cross.thick = Math.max(1, dp((float) o.optDouble("thick", 2)));
            cross.gap = dp((float) o.optDouble("gap", 4));
            cross.outline = o.optBoolean("outline", true);
            int box = (cross.size + cross.thick + dp(4)) * 2;
            if (cp == null) {
                cp = baseParams(box, box, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
                cp.gravity = Gravity.CENTER;
                // Android only lets touches pass through overlays that are at most 80% opaque.
                cp.alpha = 0.8f;
            }
            cp.width = box; cp.height = box;
            cp.x = dp((float) o.optDouble("ox", 0));
            cp.y = dp((float) o.optDouble("oy", 0));
            if (cross.isAttachedToWindow()) update(cross, cp);
            else wm.addView(cross, cp);
            cross.invalidate();
        } catch (Exception ignored) {}
    }

    private static class CrosshairView extends View {
        String style = "cross";
        int color = 0xFF00FF66, size = 30, thick = 4, gap = 8;
        boolean outline = true;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        CrosshairView(Context c) { super(c); }

        @Override
        protected void onDraw(Canvas c) {
            if (outline) paintMark(c, 0xCC000000, thick + 2);
            paintMark(c, color, thick);
        }

        private void paintMark(Canvas c, int col, float t) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            p.setColor(col);
            p.setStrokeWidth(t);
            p.setStrokeCap(Paint.Cap.BUTT);
            boolean lines = style.equals("cross") || style.equals("crossdot") || style.equals("t");
            if (lines) {
                p.setStyle(Paint.Style.STROKE);
                if (!style.equals("t")) c.drawLine(cx, cy - gap, cx, cy - size, p);
                c.drawLine(cx, cy + gap, cx, cy + size, p);
                c.drawLine(cx - gap, cy, cx - size, cy, p);
                c.drawLine(cx + gap, cy, cx + size, cy, p);
            }
            if (style.equals("circle")) {
                p.setStyle(Paint.Style.STROKE);
                c.drawCircle(cx, cy, size, p);
            }
            if (style.equals("dot") || style.equals("crossdot") || style.equals("circle")) {
                p.setStyle(Paint.Style.FILL);
                float r = style.equals("dot") ? Math.max(t, size / 4f) : t;
                c.drawCircle(cx, cy, r + (t - thick) / 2f, p);
            }
        }
    }

    // ---------- page bridge ----------
    private class Bridge {
        @JavascriptInterface public void minimize() { ui.post(OverlayService.this::hidePanel); }

        @JavascriptInterface public void close() { ui.post(OverlayService.this::stopSelf); }

        @JavascriptInterface public void crosshair(String json) { ui.post(() -> setCrosshair(json)); }

        @JavascriptInterface public void opacity(float a) {
            ui.post(() -> {
                if (pp == null) return;
                pp.alpha = Math.max(0.3f, Math.min(1f, a));
                prefs.edit().putFloat("alpha", pp.alpha).apply();
                if (panelShown) update(panel, pp);
            });
        }

        @JavascriptInterface public void copy(String text) {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Nugget tools", text));
        }

        /** Physical pixels per inch across the screen, for the ruler. */
        @JavascriptInterface public float xdpi() {
            DisplayMetrics m = getResources().getDisplayMetrics();
            return m.xdpi;
        }

        /** Timer finished: buzz and pop the window open. */
        @JavascriptInterface public void ring() {
            ui.post(() -> {
                Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
                if (v != null) v.vibrate(VibrationEffect.createWaveform(new long[]{0, 400, 200, 400, 200, 400}, -1));
                if (!panelShown) showPanel();
            });
        }
    }
}
