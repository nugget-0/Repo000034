package com.nugget.toolbox;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.Random;

/**
 * "1000% battery": draws the real battery level times ten on the status bar.
 * The last digit is the tenths of a percent, worked out from the charge counter.
 * Runs as an accessibility service because only accessibility overlays may draw on the status bar.
 */
public class BatteryService extends AccessibilityService {
    static final String PREFS = "battery1000";
    static volatile BatteryService instance;
    static volatile String lastText = "";
    static volatile String lastInfo = "";

    private WindowManager wm;
    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private BatteryView view;
    private WindowManager.LayoutParams lp;
    private boolean screenOn = true;

    // Decimal tracking
    private int lastLevel = -1;
    private long anchorC = Long.MIN_VALUE;
    private double anchorFrac = 0;
    private double full = -1;

    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener = (p, k) -> ui.post(this::applyPrefs);

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            ui.removeCallbacks(this);
            if (screenOn) ui.postDelayed(this, 2000);
        }
    };

    /** Redraws the number ten times a second so the small digits keep moving. */
    private final Runnable anim = new Runnable() {
        @Override public void run() {
            animate();
            ui.removeCallbacks(this);
            if (screenOn) ui.postDelayed(this, 100);
        }
    };

    // Smooth countdown: the shown value slides at the real drain speed and is pulled toward real readings.
    static final int MAX_ZEROS = 10000;
    private BigDecimal disp;
    private double realPct = -1, rate = 0;
    private int levelNow = -1;
    private boolean chargingNow = false;
    private long lastAnim = 0;
    private final ArrayDeque<double[]> samples = new ArrayDeque<>();
    private final Random rnd = new Random();

    // ---------- Extra dim: a dark layer over the whole screen, below the lowest brightness ----------
    static final float DIM_MAX = 95f; // never fully black, so you can always see to turn it off
    private View dimView;

    private void applyDim() {
        boolean on = prefs.getBoolean("w_dim_on", false);
        if (!on) {
            if (dimView != null && dimView.isAttachedToWindow()) try { wm.removeView(dimView); } catch (Exception ignored) {}
            return;
        }
        float level = Math.max(0, Math.min(DIM_MAX, prefs.getFloat("w_dim_level", 50f))) / 100f;
        float warm = Math.max(0, Math.min(100, prefs.getFloat("w_dim_warm", 0f))) / 100f;
        // Black, tinted towards orange for warmth (easier on the eyes at night).
        int r = Math.round(255 * 0.45f * warm), g = Math.round(110 * 0.45f * warm);
        int color = Color.argb(Math.round(255 * level), r, g, 0);
        if (dimView == null) dimView = new View(this);
        dimView.setBackgroundColor(color);

        // Big enough to cover the status bar and navigation bar in any rotation.
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        int side = Math.max(dm.widthPixels, dm.heightPixels) + dp(200);
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(side, side,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        p.x = -dp(100);
        p.y = -dp(100);
        if (Build.VERSION.SDK_INT >= 28)
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        if (Build.VERSION.SDK_INT >= 30) p.setFitInsetsTypes(0);
        try {
            if (dimView.isAttachedToWindow()) wm.updateViewLayout(dimView, p);
            else wm.addView(dimView, p);
        } catch (Exception ignored) {}
    }

    // ---------- Status bar widgets: each one is its own little window with its own position ----------
    static final String[] WIDGETS = {"temp", "wifi", "clock"};
    private final java.util.HashMap<String, WidgetView> widgets = new java.util.HashMap<>();
    private int tempTenths = Integer.MIN_VALUE;

    private void applyWidgets(boolean allowed) {
        for (String id : WIDGETS) {
            String k = "w_" + id + "_";
            WidgetView w = widgets.get(id);
            boolean on = allowed && prefs.getBoolean(k + "on", false);
            if (!on) {
                if (w != null && w.isAttachedToWindow()) try { wm.removeView(w); } catch (Exception ignored) {}
                continue;
            }
            if (w == null) {
                w = new WidgetView(this, id);
                WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT, statusBarHeight(),
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT);
                if (Build.VERSION.SDK_INT >= 28)
                    p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                w.lp = p;
                widgets.put(id, w);
            }
            w.size = dp(prefs.getFloat(k + "size", 13f));
            String wc = prefs.getString(k + "color", "");
            if (wc == null || wc.isEmpty()) wc = prefs.getString("color", "#FFFFFF");
            try { w.color = Color.parseColor(wc); } catch (Exception e) { w.color = Color.WHITE; }
            w.bold = prefs.getBoolean("bold", true);
            w.fahrenheit = "F".equals(prefs.getString("w_temp_unit", "C"));
            w.decimals = prefs.getBoolean("w_temp_dec", true);
            w.wifiMax = Math.max(1, Math.min(10, prefs.getInt("w_wifi_max", 4)));
            w.wifiBars = Math.max(0, Math.min(w.wifiMax, prefs.getInt("w_wifi_bars", 4)));
            w.arrows = prefs.getBoolean("w_wifi_arrows", true);
            w.lp.height = statusBarHeight();
            boolean left = "left".equals(prefs.getString(k + "side", id.equals("clock") ? "left" : "right"));
            w.lp.gravity = Gravity.TOP | (left ? Gravity.START : Gravity.END);
            w.lp.x = dp(prefs.getFloat(k + "x", id.equals("temp") ? 150f : id.equals("clock") ? 16f : 110f));
            w.lp.y = dp(prefs.getFloat(k + "y", 0f));
            if (id.equals("temp")) w.text = tempText(w);
            if (id.equals("clock")) {
                w.text = clockText();
                ui.removeCallbacks(clockTick);
                ui.post(clockTick);
            }
            w.restyle();
            try {
                if (w.isAttachedToWindow()) wm.updateViewLayout(w, w.lp);
                else wm.addView(w, w.lp);
            } catch (Exception ignored) {}
        }
    }

    // ---------- Clock widget ----------
    private final StringBuilder sb = new StringBuilder();
    private final java.util.Calendar cal = java.util.Calendar.getInstance();

    private String clockText() {
        cal.setTimeInMillis(System.currentTimeMillis());
        boolean h24 = prefs.getBoolean("w_clock_24", false);
        boolean sec = prefs.getBoolean("w_clock_sec", true);
        int ms = Math.max(0, Math.min(3, prefs.getInt("w_clock_ms", 3)));
        int h = cal.get(java.util.Calendar.HOUR_OF_DAY);
        sb.setLength(0);
        if (h24) { if (h < 10) sb.append('0'); sb.append(h); }
        else sb.append(h % 12 == 0 ? 12 : h % 12);
        sb.append(':');
        int m = cal.get(java.util.Calendar.MINUTE);
        if (m < 10) sb.append('0');
        sb.append(m);
        if (sec || ms > 0) {
            int sc = cal.get(java.util.Calendar.SECOND);
            sb.append(':');
            if (sc < 10) sb.append('0');
            sb.append(sc);
        }
        if (ms > 0) {
            String msx = String.valueOf(1000 + cal.get(java.util.Calendar.MILLISECOND)).substring(1, 1 + ms);
            sb.append('.').append(msx);
        }
        if (!h24 && prefs.getBoolean("w_clock_ampm", true)) sb.append(h < 12 ? " AM" : " PM");
        return sb.toString();
    }

    private final Runnable clockTick = new Runnable() {
        @Override public void run() {
            ui.removeCallbacks(this);
            WidgetView w = widgets.get("clock");
            if (w == null || !w.isAttachedToWindow() || !screenOn) return;
            String t = clockText();
            if (!t.equals(w.text)) {
                boolean sameLen = t.length() == w.text.length();
                w.text = t;
                if (sameLen) w.invalidate(); else w.restyle();
            }
            // Milliseconds redraw every frame; otherwise wake up right on the next second or minute.
            long now = System.currentTimeMillis();
            int ms = prefs.getInt("w_clock_ms", 3);
            boolean sec = prefs.getBoolean("w_clock_sec", true);
            long delay = ms > 0 ? 16 : sec ? 1000 - now % 1000 : 60000 - now % 60000;
            ui.postDelayed(this, Math.max(16, delay));
        }
    };

    private String tempText(WidgetView w) {
        if (tempTenths == Integer.MIN_VALUE) return "--°";
        double c = tempTenths / 10.0;
        double v = w.fahrenheit ? c * 9 / 5 + 32 : c;
        return (w.decimals ? String.format(java.util.Locale.US, "%.1f", v) : String.valueOf(Math.round(v))) + (w.fahrenheit ? "°F" : "°C");
    }

    private void updateTemp() {
        WidgetView w = widgets.get("temp");
        if (w == null) return;
        String t = tempText(w);
        if (!t.equals(w.text)) { w.text = t; w.restyle(); }
    }

    /** One status bar widget: battery temperature text or a fake Wi-Fi icon. */
    private static class WidgetView extends View {
        final String kind;
        WindowManager.LayoutParams lp;
        String text = "";
        float size = 36;
        int color = Color.WHITE, wifiBars = 4, wifiMax = 4;
        boolean bold = true, fahrenheit = false, decimals = true, arrows = true;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final Path tri = new Path();

        WidgetView(Context c, String kind) {
            super(c);
            this.kind = kind;
            // Own layer, so the gaps between Wi-Fi rings can be cut out cleanly.
            setLayerType(View.LAYER_TYPE_HARDWARE, null);
        }

        void restyle() {
            p.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            p.setFontFeatureSettings("tnum");
            requestLayout();
            invalidate();
        }

        private float width() {
            if (kind.equals("wifi")) return size * 1.25f + (arrows ? size * 0.45f : 0);
            p.setTextSize(size);
            return p.measureText(text);
        }

        @Override
        protected void onMeasure(int w, int h) {
            setMeasuredDimension((int) Math.ceil(width()) + 2, MeasureSpec.getSize(h));
        }

        @Override
        protected void onDraw(Canvas c) {
            float cy = getHeight() / 2f;
            if (!kind.equals("wifi")) {
                p.setTextSize(size);
                p.setColor(color);
                p.setStyle(Paint.Style.FILL);
                Paint.FontMetrics fm = p.getFontMetrics();
                c.drawText(text, 0, cy - (fm.ascent + fm.descent) / 2f, p);
                return;
            }
            // Wi-Fi fan: a wedge split into rings, the filled ones in full colour.
            float R = size * 0.62f, cx = size * 0.62f + 1, by = cy + R * 0.55f;
            float ring = R / wifiMax;
            p.setStyle(Paint.Style.FILL);
            for (int i = wifiMax - 1; i >= 0; i--) {
                float rr = ring * (i + 1);
                r.set(cx - rr, by - rr, cx + rr, by + rr);
                p.setColor(i < wifiBars ? color : (color & 0x00FFFFFF) | 0x55000000);
                c.drawArc(r, -135, 90, true, p);
                if (i > 0) {
                    // Thin gap between rings, cut out so the background shows through.
                    float gr = ring * i + ring * 0.18f;
                    r.set(cx - gr, by - gr, cx + gr, by + gr);
                    p.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));
                    c.drawArc(r, -135, 90, true, p);
                    p.setXfermode(null);
                }
            }
            if (arrows) {
                float aw = size * 0.2f, ah = size * 0.24f, ax = size * 1.3f, ay = cy + size * 0.12f;
                p.setColor(color);
                tri.reset();
                tri.moveTo(ax, ay - ah); tri.lineTo(ax - aw / 2, ay - ah * 0.1f); tri.lineTo(ax + aw / 2, ay - ah * 0.1f); tri.close();
                tri.moveTo(ax + aw * 0.9f, ay + ah); tri.lineTo(ax + aw * 0.9f - aw / 2, ay + ah * 0.1f); tri.lineTo(ax + aw * 0.9f + aw / 2, ay + ah * 0.1f); tri.close();
                c.drawPath(tri, p);
            }
        }
    }

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            screenOn = Intent.ACTION_SCREEN_ON.equals(i.getAction());
            ui.removeCallbacks(tick);
            ui.removeCallbacks(anim);
            if (screenOn) { ui.post(tick); ui.post(anim); ui.post(clockTick); }
            else ui.removeCallbacks(clockTick);
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        full = prefs.getFloat("full", -1f);
        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screen, f);
        applyPrefs();
        ui.post(tick);
        ui.post(anim);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}

    @Override
    public boolean onUnbind(Intent intent) {
        cleanup();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        cleanup();
        super.onDestroy();
    }

    private void cleanup() {
        if (instance != this) return;
        instance = null;
        ui.removeCallbacks(tick);
        ui.removeCallbacks(anim);
        ui.removeCallbacks(clockTick);
        try { unregisterReceiver(screen); } catch (Exception ignored) {}
        if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
        removeView();
        for (WidgetView w : widgets.values()) {
            if (w.isAttachedToWindow()) try { wm.removeView(w); } catch (Exception ignored) {}
        }
        widgets.clear();
        if (dimView != null && dimView.isAttachedToWindow()) try { wm.removeView(dimView); } catch (Exception ignored) {}
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        ui.post(this::applyPrefs);
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : dp(24);
    }

    private void removeView() {
        if (view != null && view.isAttachedToWindow()) {
            try { wm.removeView(view); } catch (Exception ignored) {}
        }
    }

    /** Shows, hides or restyles the number to match the settings in the app. */
    private void applyPrefs() {
        if (wm == null) return;
        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        boolean show = prefs.getBoolean("on", true) && !(landscape && prefs.getBoolean("hideLandscape", true));
        applyDim();
        applyWidgets(!(landscape && prefs.getBoolean("hideLandscape", true)));
        if (!show) { removeView(); return; }

        if (view == null) view = new BatteryView(this);
        view.textSize = dp(prefs.getFloat("size", 13f));
        try { view.color = Color.parseColor(prefs.getString("color", "#FFFFFF")); } catch (Exception e) { view.color = Color.WHITE; }
        view.icon = prefs.getBoolean("icon", true);
        view.bold = prefs.getBoolean("bold", true);
        view.rows = Math.max(1, Math.min(20, prefs.getInt("rows", 1)));
        view.fit = prefs.getBoolean("fit", true);
        view.xOffset = dp(prefs.getFloat("x", 12f));
        view.netOn = prefs.getBoolean("netOn", false);
        view.netText = prefs.getString("netText", "10G");
        view.arrows = prefs.getBoolean("arrows", true);
        view.barsOn = prefs.getBoolean("barsOn", false);
        view.barsMax = Math.max(1, Math.min(30, prefs.getInt("barsMax", 4)));
        view.bars = Math.max(0, Math.min(view.barsMax, prefs.getInt("bars", 4)));
        view.textOn = prefs.getBoolean("textOn", false);
        view.customText = prefs.getString("customText", "");
        view.restyle();

        if (lp == null) {
            lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, statusBarHeight(),
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            if (Build.VERSION.SDK_INT >= 28)
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        lp.height = statusBarHeight();
        lp.x = dp(prefs.getFloat("x", 12f));
        lp.y = dp(prefs.getFloat("y", 0f));

        try {
            if (view.isAttachedToWindow()) wm.updateViewLayout(view, lp);
            else wm.addView(view, lp);
        } catch (Exception ignored) {}
        refresh();
    }

    /** Reads the battery and redraws. */
    private void refresh() {
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null) return;
        int lvl = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int level = scale > 0 ? Math.round(lvl * 100f / scale) : lvl;
        int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        tempTenths = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        updateTemp();
        boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;

        long counter = -1;
        BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
        if (bm != null) counter = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
        if (counter == Long.MIN_VALUE || counter <= 0) counter = -1;

        double frac = fraction(level, counter);
        level = Math.max(0, Math.min(100, level));
        realPct = level >= 100 ? 100 : level + (counter > 0 ? frac : 0.5);
        if (charging != chargingNow) samples.clear();
        levelNow = level;
        chargingNow = charging;

        // Drain (or charge) speed in % per second, measured over the last few minutes.
        double now = System.currentTimeMillis() / 1000.0;
        samples.addLast(new double[]{now, realPct});
        while (samples.size() > 2 && now - samples.peekFirst()[0] > 600) samples.pollFirst();
        double[] old = samples.peekFirst();
        double span = now - old[0];
        double measured = span >= 60 ? (old[1] - realPct) / span : Double.NaN;
        double fallback = charging ? -0.01 : 0.003;
        if (Double.isNaN(measured)) rate = fallback;
        else if (charging) rate = Math.min(-0.0005, measured);
        else rate = Math.max(0.0005, measured);

        lastInfo = "Real: " + level + "% · charge counter " + (counter > 0 ? "working" : "not supported (decimals are estimated)")
                + " · " + (charging ? "charging" : "draining") + " about " + String.format(java.util.Locale.US, "%.1f", Math.abs(rate) * 3600) + "% an hour";
        if (view != null) {
            view.charging = charging;
            view.fill = level / 100f;
        }
    }

    private void animate() {
        if (realPct < 0) return;
        int zeros = Math.max(0, Math.min(MAX_ZEROS, prefs.getInt("zeros", 3)));
        int scale = Math.max(zeros + 4, 20);
        long t = System.currentTimeMillis();
        double dt = lastAnim == 0 ? 0 : Math.min(1.0, (t - lastAnim) / 1000.0);
        lastAnim = t;
        BigDecimal real = new BigDecimal(realPct);

        if (disp == null || disp.subtract(real).abs().doubleValue() > 0.3) disp = real;
        else if (dt > 0) {
            // Slide at the measured speed, with random tiny digits so even the last ones never sit still.
            BigDecimal step = new BigDecimal(rate * dt);
            if (scale > 18) step = step.add(new BigDecimal(new BigInteger((scale - 18) * 4, rnd), scale).min(BigDecimal.ONE.movePointLeft(18)));
            disp = chargingNow ? disp.add(step.abs()) : disp.subtract(step.abs());
            // Catch up with the real reading, only in the direction it's already moving.
            double diff = real.subtract(disp).doubleValue();
            double k = Math.min(1, dt * 0.5);
            if (!chargingNow && diff < 0) disp = disp.add(new BigDecimal(diff * k));
            if (chargingNow && diff > 0) disp = disp.add(new BigDecimal(diff * k));
        }
        // Stay inside the real whole level, and never above 100%.
        BigDecimal lo = BigDecimal.valueOf(levelNow), hi = BigDecimal.valueOf(Math.min(100, levelNow + 1));
        if (levelNow >= 100) lo = hi = BigDecimal.valueOf(100);
        if (disp.compareTo(lo) < 0) disp = lo;
        if (disp.compareTo(hi) > 0 || (levelNow < 100 && disp.compareTo(hi) == 0)) disp = hi.subtract(BigDecimal.ONE.movePointLeft(scale));
        if (levelNow >= 100) disp = hi;
        disp = disp.setScale(scale, RoundingMode.FLOOR);

        String text = disp.movePointRight(zeros - 2).setScale(0, RoundingMode.FLOOR).toPlainString() + "%";
        lastText = text.length() > 60 ? text.substring(0, 28) + "…" + text.substring(text.length() - 28) : text;
        if (view != null && !text.equals(view.text)) {
            view.text = text;
            view.restyle();
        }
    }

    /** How far between whole battery levels we are (0 to just under 1). */
    private double fraction(int level, long c) {
        if (level >= 100 || c <= 0) { lastLevel = level; return 0.0; }
        if (lastLevel != -1 && level != lastLevel) {
            // The whole number just ticked over: going down we're at about L.9, going up at about L.0.
            anchorFrac = level < lastLevel ? 0.95 : 0.0;
            anchorC = c;
            double est = c * 100.0 / (level + anchorFrac);
            full = full <= 0 ? est : full * 0.7 + est * 0.3;
            prefs.edit().putFloat("full", (float) full).apply();
        }
        lastLevel = level;
        if (full <= 0) full = c * 100.0 / (level + 0.5);
        double frac = anchorC != Long.MIN_VALUE
                ? anchorFrac + (c - anchorC) / (full / 100.0)
                : c * 100.0 / full - level;
        if (anchorC == Long.MIN_VALUE && (frac > 1.5 || frac < -0.5)) {
            // Saved size is way off (new battery or different units): start again.
            full = c * 100.0 / (level + 0.5);
            frac = 0.5;
        }
        return Math.max(0, Math.min(0.9999999, frac));
    }

    /**
     * Everything drawn on the status bar, left to right:
     * custom text, network type with data arrows, signal bars, then the battery number (in one or more rows) and icon.
     */
    private static class BatteryView extends View {
        String text = "", netText = "10G", customText = "";
        float textSize = 36, fill = 1;
        int color = Color.WHITE, rows = 1, xOffset = 0, bars = 4, barsMax = 4;
        boolean icon = true, bold = true, charging = false, fit = true;
        boolean netOn = false, arrows = true, barsOn = false, textOn = false;
        private final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sp = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ip = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final Path bolt = new Path();
        private final Path tri = new Path();

        // Worked out in layoutAll()
        private String[] lines = {""};
        private float numSize, numW, gap, textW, netW, barsW, iconW;

        BatteryView(Context c) { super(c); }

        void restyle() {
            Typeface tf = bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT;
            tp.setTypeface(tf);
            tp.setColor(color);
            // Same-width digits, so the icon doesn't wobble while the number counts down.
            tp.setFontFeatureSettings("tnum");
            sp.setTypeface(tf);
            sp.setColor(color);
            requestLayout();
            invalidate();
        }

        private float layoutAll(float h) {
            gap = textSize * 0.45f;
            sp.setTextSize(textSize);
            textW = textOn && !customText.isEmpty() ? sp.measureText(customText) : 0;
            sp.setTextSize(textSize * 0.72f);
            netW = netOn && !netText.isEmpty() ? sp.measureText(netText) : 0;
            barsW = barsOn ? barsMax * textSize * 0.2f + (barsMax - 1) * textSize * 0.08f : 0;
            iconW = icon ? textSize * 1.15f : 0;

            // Split the number into rows; the last row keeps the % sign.
            int n = Math.max(1, Math.min(rows, text.length()));
            int chunk = (int) Math.ceil(text.length() / (double) n);
            n = Math.max(1, (int) Math.ceil(text.length() / (double) Math.max(1, chunk)));
            lines = new String[n];
            for (int i = 0; i < n; i++) lines[i] = text.substring(Math.min(text.length(), i * chunk), Math.min(text.length(), (i + 1) * chunk));

            // Rows have to share the status bar height.
            numSize = Math.min(textSize, h / (n * 1.12f));
            tp.setTextSize(numSize);
            numW = 0;
            for (String l : lines) numW = Math.max(numW, tp.measureText(l));

            float others = 0;
            if (textW > 0) others += textW + gap;
            if (netW > 0) others += netW + gap;
            if (barsW > 0) others += barsW + gap;
            if (iconW > 0) others += iconW + gap * 0.8f;
            if (fit && numW > 0) {
                // Shrink the number so the whole thing stays on screen.
                float room = getResources().getDisplayMetrics().widthPixels - xOffset - others - textSize;
                if (numW > room && room > 0) {
                    numSize *= room / numW;
                    tp.setTextSize(numSize);
                    numW = 0;
                    for (String l : lines) numW = Math.max(numW, tp.measureText(l));
                }
            }
            return others + numW;
        }

        @Override
        protected void onMeasure(int w, int h) {
            int height = MeasureSpec.getSize(h);
            setMeasuredDimension((int) Math.ceil(layoutAll(height)) + 2, height);
        }

        @Override
        protected void onDraw(Canvas c) {
            float hgt = getHeight(), cy = hgt / 2f;
            layoutAll(hgt);
            float x = 0;

            if (textW > 0) {
                sp.setTextSize(textSize);
                Paint.FontMetrics fm = sp.getFontMetrics();
                c.drawText(customText, x, cy - (fm.ascent + fm.descent) / 2f, sp);
                x += textW + gap;
            }

            if (netW > 0) {
                sp.setTextSize(textSize * 0.72f);
                Paint.FontMetrics fm = sp.getFontMetrics();
                float th = fm.descent - fm.ascent;
                float top = arrows ? cy - textSize * 0.62f : cy - th / 2f;
                c.drawText(netText, x, top - fm.ascent, sp);
                if (arrows) {
                    // Little up and down data arrows under the network text, like the real one.
                    float aw = textSize * 0.22f, ah = textSize * 0.26f, ay = cy + textSize * 0.3f, mx = x + netW / 2f;
                    ip.setStyle(Paint.Style.FILL);
                    ip.setColor(color);
                    tri.reset();
                    tri.moveTo(mx - aw * 1.2f, ay - ah / 2); tri.lineTo(mx - aw * 1.2f - aw / 2, ay + ah / 2 - ah * 0.1f); tri.lineTo(mx - aw * 1.2f + aw / 2, ay + ah / 2 - ah * 0.1f); tri.close();
                    tri.moveTo(mx + aw * 1.2f, ay + ah / 2); tri.lineTo(mx + aw * 1.2f - aw / 2, ay - ah / 2 + ah * 0.1f); tri.lineTo(mx + aw * 1.2f + aw / 2, ay - ah / 2 + ah * 0.1f); tri.close();
                    c.drawPath(tri, ip);
                }
                x += netW + gap;
            }

            if (barsW > 0) {
                float bw = textSize * 0.2f, bg = textSize * 0.08f, full = textSize * 0.85f, bottom = cy + full / 2f;
                ip.setStyle(Paint.Style.FILL);
                for (int i = 0; i < barsMax; i++) {
                    float bh = full * (0.3f + 0.7f * (barsMax == 1 ? 1 : i / (float) (barsMax - 1)));
                    ip.setColor(i < bars ? color : (color & 0x00FFFFFF) | 0x55000000);
                    c.drawRect(x, bottom - bh, x + bw, bottom, ip);
                    x += bw + bg;
                }
                x += gap - bg;
            }

            // The battery number, right-aligned, one or more rows centred on the bar.
            tp.setTextSize(numSize);
            Paint.FontMetrics fm = tp.getFontMetrics();
            float lh = numSize * 1.12f;
            float firstBase = cy - (lines.length * lh) / 2f + lh / 2f - (fm.ascent + fm.descent) / 2f;
            for (int i = 0; i < lines.length; i++) {
                c.drawText(lines[i], x + numW - tp.measureText(lines[i]), firstBase + i * lh, tp);
            }
            x += numW;
            if (iconW <= 0) return;

            x += gap * 0.8f;
            float bw = textSize * 1.05f, bh = textSize * 0.62f, sw = Math.max(1.5f, textSize / 14f);
            r.set(x, cy - bh / 2, x + bw, cy + bh / 2);
            ip.setColor(color);
            ip.setStyle(Paint.Style.STROKE);
            ip.setStrokeWidth(sw);
            c.drawRoundRect(r, sw * 1.5f, sw * 1.5f, ip);
            ip.setStyle(Paint.Style.FILL);
            c.drawRect(r.right, cy - bh / 5, r.right + sw * 1.6f, cy + bh / 5, ip);
            float pad = sw * 1.4f;
            ip.setColor(fill <= 0.15f && !charging ? 0xFFFF4444 : color);
            c.drawRect(r.left + pad, r.top + pad, r.left + pad + (bw - pad * 2) * Math.max(0.04f, fill), r.bottom - pad, ip);
            if (charging) {
                float mx = r.centerX(), h2 = bh * 0.42f;
                bolt.reset();
                bolt.moveTo(mx + h2 * 0.25f, cy - h2);
                bolt.lineTo(mx - h2 * 0.5f, cy + h2 * 0.15f);
                bolt.lineTo(mx, cy + h2 * 0.15f);
                bolt.lineTo(mx - h2 * 0.25f, cy + h2);
                bolt.lineTo(mx + h2 * 0.5f, cy - h2 * 0.15f);
                bolt.lineTo(mx, cy - h2 * 0.15f);
                bolt.close();
                ip.setColor(0xFF000000);
                ip.setStyle(Paint.Style.STROKE);
                ip.setStrokeWidth(sw);
                c.drawPath(bolt, ip);
                ip.setStyle(Paint.Style.FILL);
                ip.setColor(0xFFFFC61A);
                c.drawPath(bolt, ip);
            }
        }
    }
}
