package com.gathin.tvhome;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local addition (not upstream): the Power screen, opened with OK on the Home power pill. The total, its source,
 * voltage and power, then a card per breaker, busiest first, with its share of the total. OK on a breaker's card asks
 * "Turn off …?" (Cancel focused) and switches it through Home Assistant. The mains breakers stay view only: switching
 * them off from the sofa could cut the TV, the board and the router, with nothing left to switch them back on; offline
 * breakers cannot be switched. Reads Home Assistant every 5 seconds while open (see {@link PowerData}); Back closes it.
 */
public class PowerActivity extends Activity {
    private static final String TAG = "TvHome.Power";
    private static final long REFRESH_MS = 5_000;
    private static final int COLUMNS = 3;
    private static final int BG = 0xFF121416, CARD = 0xFF24272A, TEXT = 0xFFF2F2F0, MUTED = 0xFF9A9A96,
            TRACK = 0xFF3A3D40, BAR = 0xFFEF9F27, OFFLINE_BORDER = 0xFFA32D2D;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private TextView total, detail, status;
    private GridLayout grid;
    private Typeface regular, medium;
    private boolean resumed, loading;
    private String error;
    /** The breaker whose card has focus, kept across the refreshes that rebuild the grid. */
    private String focusedId;
    /** A breaker being switched, shown as "Turning off…" until Home Assistant reports the new state. */
    private String switching;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!resumed) return;
            fetch();
            render();
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PowerData.PREFS, MODE_PRIVATE);
        try {
            regular = getResources().getFont(R.font.outfit_regular);
            medium = getResources().getFont(R.font.outfit_medium);
        } catch (Exception e) {
            regular = Typeface.DEFAULT;
            medium = Typeface.DEFAULT_BOLD;
        }
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(64), dp(44), dp(64), dp(32));
        root.addView(column, new FrameLayout.LayoutParams(-1, -1));

        column.addView(text("Power", 16, MUTED, medium));
        total = text("", 56, TEXT, medium);
        column.addView(total);
        detail = text("", 20, MUTED, regular);
        column.addView(detail);
        status = text("", 15, MUTED, regular);
        status.setPadding(0, dp(4), 0, dp(20));
        column.addView(status);
        grid = new GridLayout(this);
        grid.setColumnCount(COLUMNS);
        column.addView(grid, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        handler.removeCallbacks(tick);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.shutdownNow();
    }

    private void fetch() {
        if (loading) return;
        loading = true;
        worker.execute(() -> {
            String failed = null;
            try {
                PowerData.refresh(this, prefs);
            } catch (Exception e) {
                Log.w(TAG, "Home Assistant read failed: " + e);
                failed = "Couldn't reach Home Assistant.";
            }
            String result = failed;
            handler.post(() -> {
                loading = false;
                error = result;
                if (!isDestroyed()) render();
            });
        });
    }

    private void render() {
        PowerData d = PowerData.cached(prefs);
        if (!PowerData.configured(prefs)) {
            total.setText("Not set up");
            detail.setText("Push the Home Assistant settings with launcher/ha-power.sh.");
            status.setText("");
            grid.removeAllViews();
            return;
        }
        if (d == null) {
            total.setText("–");
            detail.setText(error != null ? error : "Reading Home Assistant…");
            status.setText("");
            grid.removeAllViews();
            return;
        }
        total.setText(d.totalAmpsText());
        StringBuilder s = new StringBuilder(d.source != null ? d.source : d.estimate ? "Sum of the breakers" : "Total");
        if (d.volts != null) s.append(" · ").append(String.format(Locale.ROOT, "%.0f V", d.volts));
        if (d.amps != null && d.total != null) s.append(" · ").append(d.totalText());
        detail.setText(s);
        long age = Math.max(0, (System.currentTimeMillis() - PowerData.cachedAt(prefs)) / 1000);
        String ago = age < 60 ? age + " s ago" : age / 60 + " min ago";
        status.setText(error != null ? error + " Last reading " + ago + "."
                : "Updated " + ago + "  ·  Select a breaker and press OK to switch it");

        View focused = grid.findFocus();
        if (focused != null) {
            while (focused.getParent() != grid && focused.getParent() instanceof View) focused = (View) focused.getParent();
            if (focused.getTag() instanceof String) focusedId = (String) focused.getTag();
        }
        grid.removeAllViews();
        int gap = dp(14);
        int width = (getResources().getDisplayMetrics().widthPixels - dp(128) - gap * (COLUMNS - 1)) / COLUMNS;
        int i = 0;
        for (PowerData.Breaker b : d.circuits) {
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = width;
            lp.setMargins(0, 0, i % COLUMNS == COLUMNS - 1 ? 0 : gap, gap);
            grid.addView(card(b, d.amps != null ? d.amps : d.total), lp);
            i++;
        }
        for (PowerData.Breaker b : d.mains) {
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = width;
            lp.setMargins(0, 0, i % COLUMNS == COLUMNS - 1 ? 0 : gap, gap);
            grid.addView(card(b, null), lp);
            i++;
        }
        View again = focusedId != null ? grid.findViewWithTag(focusedId) : null;
        if (again == null || !again.isFocusable()) {
            again = null;
            for (int k = 0; k < grid.getChildCount() && again == null; k++) {
                if (grid.getChildAt(k).isFocusable()) again = grid.getChildAt(k);
            }
        }
        if (again != null) again.requestFocus();
    }

    /** OK on a card: confirm, then switch the breaker through Home Assistant. */
    private void confirmSwitch(PowerData.Breaker b) {
        boolean turnOn = b.state != PowerData.State.ON;
        String verb = turnOn ? "Turn on" : "Turn off";
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this,
                android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(verb + " " + b.label + "?")
                .setMessage(turnOn ? "This switches the breaker back on."
                        : "Everything on this breaker loses power until it is switched back on.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton(verb, (d, w) -> switchBreaker(b, turnOn))
                .create();
        dialog.show();
        View cancel = dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE);
        if (cancel != null) cancel.requestFocus();
    }

    private void switchBreaker(PowerData.Breaker b, boolean on) {
        switching = b.id;
        render();
        worker.execute(() -> {
            String failed = null;
            try {
                PowerData.setSwitch(prefs, b.id, on);
                PowerData.refresh(this, prefs);
            } catch (Exception e) {
                Log.w(TAG, "switching " + b.id + " failed: " + e);
                failed = "Couldn't switch " + b.label + ". Try again.";
            }
            String result = failed;
            handler.post(() -> {
                switching = null;
                if (isDestroyed()) return;
                if (result != null) android.widget.Toast.makeText(this, result, android.widget.Toast.LENGTH_LONG).show();
                render();
            });
        });
    }

    /** A breaker's card: name and state, its current, a bar for its share of the total, its voltage and power. */
    private View card(PowerData.Breaker b, Double total) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(14), dp(18), dp(14));
        boolean mains = total == null;
        boolean switchable = !mains && b.state != PowerData.State.OFFLINE;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(14));
        if (b.state == PowerData.State.OFFLINE) bg.setStroke(dp(1), OFFLINE_BORDER);
        c.setBackground(bg);
        c.setTag(b.id);
        if (switchable) {
            c.setFocusable(true);
            c.setClickable(true);
            c.setOnClickListener(v -> confirmSwitch(b));
            c.setOnFocusChangeListener((v, has) -> {
                bg.setStroke(has ? dp(3) : b.state == PowerData.State.OFFLINE ? dp(1) : 0,
                        has ? TEXT : OFFLINE_BORDER);
                v.animate().scaleX(has ? 1.03f : 1f).scaleY(has ? 1.03f : 1f).setDuration(120).start();
            });
        }

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        TextView name = text(b.label, 19, TEXT, regular);
        top.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        int stateColor = b.state == PowerData.State.ON ? TopPower.ON
                : b.state == PowerData.State.OFF ? TopPower.OFF : TopPower.OFFLINE;
        String stateText = b.id.equals(switching) ? (b.state == PowerData.State.ON ? "Turning off…" : "Turning on…")
                : b.state == PowerData.State.ON ? "On" : b.state == PowerData.State.OFF ? "Off" : "Offline";
        TextView state = text(stateText, 16, stateColor, regular);
        state.setGravity(Gravity.END);
        top.addView(state);
        c.addView(top);

        boolean on = b.state == PowerData.State.ON;
        Double share = shareOf(b, total);
        TextView watts = text(on ? PowerData.reading(b) : "—", 32, on ? TEXT : MUTED, medium);
        watts.setPadding(0, dp(4), 0, dp(8));
        c.addView(watts);

        if (share != null) {
            FrameLayout track = new FrameLayout(this);
            GradientDrawable t = new GradientDrawable();
            t.setColor(TRACK);
            t.setCornerRadius(dp(3));
            track.setBackground(t);
            View fill = new View(this);
            GradientDrawable f = new GradientDrawable();
            f.setColor(BAR);
            f.setCornerRadius(dp(3));
            fill.setBackground(f);
            int barWidth = (int) Math.round(share * (cardInnerWidth()));
            track.addView(fill, new FrameLayout.LayoutParams(Math.max(share > 0 ? dp(3) : 0, barWidth), dp(6)));
            c.addView(track, new LinearLayout.LayoutParams(-1, dp(6)));
        } else {
            View spacer = new View(this);
            c.addView(spacer, new LinearLayout.LayoutParams(-1, dp(6)));
        }

        String sub;
        if (b.state == PowerData.State.OFFLINE) {
            sub = "Not reachable in eWeLink";
        } else {
            StringBuilder s = new StringBuilder();
            if (b.volts != null) s.append(String.format(Locale.ROOT, "%.0f V", b.volts));
            if (b.watts != null && b.amps != null) s.append(s.length() > 0 ? " · " : "").append(PowerData.watts(b.watts));
            if (share != null) s.append(s.length() > 0 ? " · " : "").append(Math.round(100 * share)).append("% of total");
            sub = s.toString();
        }
        if (mains) sub = sub.isEmpty() ? "Main supply · view only" : sub + " · main supply, view only";
        TextView small = text(sub, 14, MUTED, regular);
        small.setPadding(0, dp(8), 0, 0);
        c.addView(small);
        return c;
    }

    /**
     * A breaker's share of the total (0 to 1): by current when the total is in amps and the breaker reports one,
     * else by power; null when it is off, offline or there is no total.
     */
    private static Double shareOf(PowerData.Breaker b, Double total) {
        if (b.state != PowerData.State.ON || total == null || total <= 0) return null;
        Double part = b.amps != null ? b.amps : b.watts;
        return part == null ? null : Math.max(0, Math.min(1, part / total));
    }

    private int cardInnerWidth() {
        int gap = dp(14);
        int width = (getResources().getDisplayMetrics().widthPixels - dp(128) - gap * (COLUMNS - 1)) / COLUMNS;
        return width - dp(36);
    }

    private TextView text(String s, float sp, int color, Typeface face) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(face);
        t.setIncludeFontPadding(false);
        t.setSingleLine(true);
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
