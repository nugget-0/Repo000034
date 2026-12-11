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

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            screenOn = Intent.ACTION_SCREEN_ON.equals(i.getAction());
            ui.removeCallbacks(tick);
            ui.removeCallbacks(anim);
            if (screenOn) { ui.post(tick); ui.post(anim); }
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
        try { unregisterReceiver(screen); } catch (Exception ignored) {}
        if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
        removeView();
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
        if (!show) { removeView(); return; }

        if (view == null) view = new BatteryView(this);
        view.textSize = dp(prefs.getFloat("size", 13f));
        try { view.color = Color.parseColor(prefs.getString("color", "#FFFFFF")); } catch (Exception e) { view.color = Color.WHITE; }
        view.icon = prefs.getBoolean("icon", true);
        view.bold = prefs.getBoolean("bold", true);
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

    /** The number plus a small battery icon, drawn like the real status bar one. */
    private static class BatteryView extends View {
        String text = "";
        float textSize = 36, fill = 1;
        int color = Color.WHITE;
        boolean icon = true, bold = true, charging = false;
        private final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ip = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final Path bolt = new Path();

        BatteryView(Context c) { super(c); }

        void restyle() {
            tp.setTextSize(textSize);
            tp.setColor(color);
            tp.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            // Same-width digits, so the icon doesn't wobble while the number counts down.
            tp.setFontFeatureSettings("tnum");
            requestLayout();
            invalidate();
        }

        private float iconW() { return icon ? textSize * 1.15f + textSize * 0.35f : 0; }

        @Override
        protected void onMeasure(int w, int h) {
            int width = (int) Math.ceil(tp.measureText(text) + iconW()) + 2;
            setMeasuredDimension(width, MeasureSpec.getSize(h));
        }

        @Override
        protected void onDraw(Canvas c) {
            float cy = getHeight() / 2f;
            Paint.FontMetrics fm = tp.getFontMetrics();
            float base = cy - (fm.ascent + fm.descent) / 2f;
            c.drawText(text, 0, base, tp);
            if (!icon) return;

            float x = tp.measureText(text) + textSize * 0.35f;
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
