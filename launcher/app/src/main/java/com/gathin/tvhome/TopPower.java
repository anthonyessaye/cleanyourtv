package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.Log;
import android.view.View;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local addition (not upstream): the breaker box on Home, a glass card in the top right under the pills. The total
 * and its source on top ("⚡ 2.29 A   Mains"; OK on the card opens the Power screen), then one line per
 * breaker, busiest first, in amps:
 *   ●  Lines      1.95 A
 *   ●  Washer     0.13 A
 *   ●  AC         off
 *   ●  Water      offline
 * Green on, gray off, red offline. Reads Home Assistant every 15 seconds while Home is visible and nothing otherwise
 * (see {@link PowerData}); a reading older than five minutes is hidden.
 */
final class TopPower {
    private static final String TAG = "TvHome.Power";
    private static final long REFRESH_MS = 15_000;
    private static final long STALE_MS = 5L * 60 * 1000;
    static final int MAX_LINES = 6;
    static final int ON = 0xFF5DCAA5, OFF = 0xFF8A8A86, OFFLINE = 0xFFF09595, DIM = 0xB3FFFFFF;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Context context;
    private final View card, divider;
    private final TextView total, source;
    private final android.widget.LinearLayout list;
    private final SharedPreferences prefs;
    private boolean active, closed, loading;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!active || closed) return;
            fetch();
            show();
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    TopPower(Context context, View card, TextView total, TextView source, View divider,
             android.widget.LinearLayout list) {
        this.context = context.getApplicationContext();
        this.card = card;
        this.total = total;
        this.source = source;
        this.divider = divider;
        this.list = list;
        this.prefs = context.getSharedPreferences(PowerData.PREFS, Context.MODE_PRIVATE);
        show();
    }

    void start() {
        if (closed) return;
        active = true;
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    void stop() {
        active = false;
        handler.removeCallbacks(tick);
    }

    void close() {
        stop();
        closed = true;
        worker.shutdownNow();
    }

    /** True while the card is on screen, so the remote can reach it. */
    boolean shown() {
        return card.getVisibility() == View.VISIBLE;
    }

    private void show() {
        PowerData d = PowerData.cached(prefs);
        long age = System.currentTimeMillis() - PowerData.cachedAt(prefs);
        boolean known = d != null && !d.isEmpty();
        boolean fresh = known && age >= 0 && age < STALE_MS;
        // A reading that has gone stale (board down, power cut, Wi-Fi gone) says so rather than vanishing; the pill
        // still opens the Power screen, which says what failed.
        card.setVisibility(known ? View.VISIBLE : View.GONE);
        boolean lines = fresh && !d.circuits.isEmpty();
        list.setVisibility(lines ? View.VISIBLE : View.GONE);
        divider.setVisibility(lines ? View.VISIBLE : View.GONE);
        if (!known) return;
        if (!fresh) {
            total.setText(staleText(age));
            source.setText("");
            return;
        }
        total.setText("⚡ " + d.totalAmpsText());
        source.setText(d.source != null ? d.source : d.estimate ? "Sum of breakers" : "");
        rows(d);
    }

    /** "⚡ No data · 12 min", "⚡ No data · 3 h". */
    static String staleText(long ageMs) {
        long min = Math.max(0, ageMs) / 60_000;
        return "⚡ No data · " + (min < 60 ? min + " min" : min / 60 + " h");
    }

    static String pillText(PowerData d) {
        return "⚡ " + d.totalAmpsText() + (d.source != null ? " · " + d.source : "");
    }

    /** One row per breaker: a coloured dot and the name on the left, the reading flush right. */
    private void rows(PowerData d) {
        list.removeAllViews();
        Context c = list.getContext();
        float density = c.getResources().getDisplayMetrics().density;
        android.graphics.Typeface face = source.getTypeface();
        int shown = 0;
        for (PowerData.Breaker br : d.circuits) {
            if (shown == MAX_LINES - 1 && d.circuits.size() > MAX_LINES) {
                TextView more = row(c, face, "+" + (d.circuits.size() - shown) + " more on the Power screen", DIM);
                list.addView(more);
                break;
            }
            int color = br.state == PowerData.State.ON ? ON : br.state == PowerData.State.OFF ? OFF : OFFLINE;
            android.widget.LinearLayout r = new android.widget.LinearLayout(c);
            r.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            r.setPadding(0, shown == 0 ? 0 : Math.round(8 * density), 0, 0);
            SpannableStringBuilder name = new SpannableStringBuilder("●  " + br.label);
            name.setSpan(new ForegroundColorSpan(color), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            TextView left = row(c, face, "", 0xF2FFFFFF);
            left.setText(name);
            r.addView(left, new android.widget.LinearLayout.LayoutParams(0, -2, 1));
            TextView right = row(c, face, PowerData.reading(br), br.state == PowerData.State.ON ? 0xF2FFFFFF : color);
            right.setGravity(android.view.Gravity.END);
            android.widget.LinearLayout.LayoutParams rlp = new android.widget.LinearLayout.LayoutParams(-2, -2);
            rlp.setMarginStart(Math.round(24 * density));
            r.addView(right, rlp);
            list.addView(r);
            shown++;
        }
    }

    private static TextView row(Context c, android.graphics.Typeface face, String text, int color) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTypeface(face);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setIncludeFontPadding(false);
        t.setLetterSpacing(0.02f);
        return t;
    }

    private void fetch() {
        if (loading) return;
        loading = true;
        worker.execute(() -> {
            try {
                PowerData.refresh(context, prefs);
            } catch (Exception e) {
                Log.w(TAG, "Home Assistant read failed: " + e);
            }
            handler.post(() -> {
                loading = false;
                if (!closed) show();
            });
        });
    }
}
