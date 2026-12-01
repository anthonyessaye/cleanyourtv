package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Local addition (not upstream): the breaker box as Home Assistant reports it, for the Home lines (TopPower) and the
 * Power screen (PowerActivity). The eWeLink breakers come in through the SonoffLAN integration.
 *
 * A breaker is any switch.X with a sensor.X_power next to it (sensor.X_voltage and sensor.X_current are read when
 * present), so a metered device added to Home Assistant later shows up on its own. The "mains" breakers measure a
 * whole supply: when one reports, its power is the total and its name the source. Without a mains reading the total
 * is the sum of the other breakers, an estimate when mains are listed.
 *
 * Settings come from {@link #FILE_NAME}, pushed through ThemeProvider (launcher/ha-power.sh):
 *   {"url": "http://192.168.1.10:8123", "token": "<long-lived token>",
 *    "labels": {"switch.washer_x": "Washer"}, "hide": ["switch.something_y"], "mains": ["switch.main_z"]}
 * The file is taken into private storage ("top_power" preferences) and deleted at once; an empty url or token clears
 * the settings. The last reading is kept there too, so Home and the Power screen show it at once.
 */
final class PowerData {
    static final String FILE_NAME = "home-assistant.json";
    static final String PREFS = "top_power";
    private static final String TAG = "TvHome.Power";
    static final int MAX_LABEL = 16;

    enum State { ON, OFF, OFFLINE }

    static final class Breaker {
        final String id, label;
        final State state;
        final Double watts, volts, amps;

        Breaker(String id, String label, State state, Double watts, Double volts, Double amps) {
            this.id = id;
            this.label = label;
            this.state = state;
            this.watts = watts;
            this.volts = volts;
            this.amps = amps;
        }
    }

    /** Mains first (in id order), then the other breakers: on and busiest first, then off, then offline. */
    final List<Breaker> mains, circuits;
    /** The total in watts, or null when nothing reports power. */
    final Double total;
    /** True when the totals are the circuits' sum standing in for a mains that reports nothing. */
    final boolean estimate;
    /** The names of the mains that report, joined, or null. */
    final String source;
    /** The voltage, and the total current in amps (same rules as the total power), each null when unknown. */
    final Double volts, amps;

    private PowerData(List<Breaker> mains, List<Breaker> circuits, Double total, boolean estimate, String source,
                      Double volts, Double amps) {
        this.mains = mains;
        this.circuits = circuits;
        this.total = total;
        this.estimate = estimate;
        this.source = source;
        this.volts = volts;
        this.amps = amps;
    }

    boolean isEmpty() {
        return mains.isEmpty() && circuits.isEmpty();
    }

    /** Home Assistant's /api/states answer, read with these settings. */
    static PowerData from(JSONArray states, Settings s) {
        Map<String, JSONObject> byId = new HashMap<>();
        for (int i = 0; i < states.length(); i++) {
            JSONObject o = states.optJSONObject(i);
            if (o != null) byId.put(o.optString("entity_id", ""), o);
        }
        List<Breaker> mains = new ArrayList<>(), circuits = new ArrayList<>();
        for (String id : byId.keySet()) {
            if (!id.startsWith("switch.") || s.hide.contains(id)) continue;
            String object = id.substring("switch.".length());
            if (!byId.containsKey("sensor." + object + "_power")) continue;
            String st = byId.get(id).optString("state", "");
            State state = "on".equals(st) ? State.ON : "off".equals(st) ? State.OFF : State.OFFLINE;
            Breaker b = new Breaker(id, label(id, byId, s), state,
                    state == State.OFFLINE ? null : number(byId.get("sensor." + object + "_power")),
                    number(byId.get("sensor." + object + "_voltage")),
                    number(byId.get("sensor." + object + "_current")));
            (s.mains.contains(id) ? mains : circuits).add(b);
        }
        mains.sort((a, b) -> a.id.compareTo(b.id));
        circuits.sort(PowerData::busiestFirst);
        return summarise(mains, circuits);
    }

    private static PowerData summarise(List<Breaker> mains, List<Breaker> circuits) {
        double mainsW = 0, circuitsW = 0, mainsA = 0, circuitsA = 0;
        boolean mainsPower = false, circuitsPower = false, mainsAmps = false, circuitsAmps = false;
        List<String> sources = new ArrayList<>();
        Double volts = null;
        for (Breaker b : mains) {
            if (b.watts != null) {
                mainsW += b.watts;
                mainsPower = true;
                sources.add(b.label);
            }
            if (b.amps != null && b.state != State.OFFLINE) { mainsA += b.amps; mainsAmps = true; }
            if (volts == null && b.state != State.OFFLINE) volts = b.volts;
        }
        for (Breaker b : circuits) {
            if (b.watts != null) { circuitsW += b.watts; circuitsPower = true; }
            if (b.amps != null && b.state == State.ON) { circuitsA += b.amps; circuitsAmps = true; }
            if (volts == null && b.state != State.OFFLINE) volts = b.volts;
        }
        Double total = mainsPower ? (Double) mainsW : circuitsPower ? (Double) circuitsW : null;
        boolean estimate = !mainsPower && circuitsPower && !mains.isEmpty();
        Double amps = mainsPower ? (mainsAmps ? (Double) mainsA : null) : circuitsAmps ? (Double) circuitsA : null;
        return new PowerData(mains, circuits, total, estimate, mainsPower ? String.join(" + ", sources) : null,
                volts, amps);
    }

    private static int busiestFirst(Breaker a, Breaker b) {
        if (a.state != b.state) return a.state.ordinal() - b.state.ordinal();
        double wa = a.amps != null ? a.amps : a.watts != null ? a.watts / 230 : -1;
        double wb = b.amps != null ? b.amps : b.watts != null ? b.watts / 230 : -1;
        if (wa != wb) return wa > wb ? -1 : 1;
        return a.label.compareToIgnoreCase(b.label);
    }

    private static String label(String id, Map<String, JSONObject> byId, Settings s) {
        String label = s.labels.get(id);
        if (label == null) {
            JSONObject attrs = byId.get(id).optJSONObject("attributes");
            label = attrs == null ? "" : attrs.optString("friendly_name", "").trim();
            if (label.isEmpty()) label = id.substring("switch.".length());
        }
        return label.length() > MAX_LABEL ? label.substring(0, MAX_LABEL - 1) + "…" : label;
    }

    /** A sensor's number, or null when it is missing, unavailable or not a number. */
    private static Double number(JSONObject state) {
        if (state == null) return null;
        try {
            double v = Double.parseDouble(state.optString("state", ""));
            return Double.isNaN(v) || Double.isInfinite(v) ? null : v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String watts(double w) {
        if (Math.abs(w) >= 10_000) return String.format(Locale.ROOT, "%.1f kW", w / 1000);
        if (Math.abs(w) >= 1000) return String.format(Locale.ROOT, "%.2f kW", w / 1000);
        return String.format(Locale.ROOT, "%.0f W", w);
    }

    static String amps(double a) {
        return String.format(Locale.ROOT, Math.abs(a) >= 10 ? "%.1f A" : "%.2f A", a);
    }

    /** "436 W", "≈ 297 W" or "–". */
    String totalText() {
        return total == null ? "–" : (estimate ? "≈ " : "") + watts(total);
    }

    /** "2.29 A", "≈ 1.43 A", or the power when no breaker reports a current. */
    String totalAmpsText() {
        return amps == null ? totalText() : (estimate ? "≈ " : "") + amps(amps);
    }

    /** What a breaker reads: its current when on (its power when it reports no current), else off or offline. */
    static String reading(Breaker b) {
        switch (b.state) {
            case ON: return b.amps != null ? amps(b.amps) : b.watts != null ? watts(b.watts) : "on";
            case OFF: return "off";
            default: return "offline";
        }
    }

    // ---- The cached reading, so Home and the Power screen show it at once ----

    String toJson() throws Exception {
        JSONObject o = new JSONObject().put("mains", list(mains)).put("circuits", list(circuits))
                .put("estimate", estimate);
        if (total != null) o.put("total", total);
        if (source != null) o.put("source", source);
        if (volts != null) o.put("volts", volts);
        if (amps != null) o.put("amps", amps);
        return o.toString();
    }

    static PowerData fromJson(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        return new PowerData(breakers(o.getJSONArray("mains")), breakers(o.getJSONArray("circuits")),
                o.has("total") ? o.getDouble("total") : null, o.optBoolean("estimate"),
                o.has("source") ? o.getString("source") : null,
                o.has("volts") ? o.getDouble("volts") : null, o.has("amps") ? o.getDouble("amps") : null);
    }

    private static JSONArray list(List<Breaker> bs) throws Exception {
        JSONArray a = new JSONArray();
        for (Breaker b : bs) {
            JSONObject o = new JSONObject().put("id", b.id).put("label", b.label).put("state", b.state.name());
            if (b.watts != null) o.put("watts", b.watts);
            if (b.volts != null) o.put("volts", b.volts);
            if (b.amps != null) o.put("amps", b.amps);
            a.put(o);
        }
        return a;
    }

    private static List<Breaker> breakers(JSONArray a) throws Exception {
        List<Breaker> bs = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i);
            bs.add(new Breaker(o.getString("id"), o.getString("label"), State.valueOf(o.getString("state")),
                    o.has("watts") ? o.getDouble("watts") : null, o.has("volts") ? o.getDouble("volts") : null,
                    o.has("amps") ? o.getDouble("amps") : null));
        }
        return bs;
    }

    /** The last reading and when it was taken, or null when there is none or it does not parse. */
    static PowerData cached(SharedPreferences prefs) {
        String json = prefs.getString("reading", "");
        if (json.isEmpty() || !configured(prefs)) return null;
        try {
            return fromJson(json);
        } catch (Exception e) {
            return null;
        }
    }

    static long cachedAt(SharedPreferences prefs) {
        return prefs.getLong("time", 0);
    }

    static boolean configured(SharedPreferences prefs) {
        return !prefs.getString("url", "").isEmpty() && !prefs.getString("token", "").isEmpty();
    }

    // ---- Reading Home Assistant (worker threads only) ----

    /**
     * Takes in a pushed settings file if there is one, then reads Home Assistant and caches the result. Returns the
     * new reading, or null when not configured; throws when Home Assistant cannot be read.
     */
    static PowerData refresh(Context context, SharedPreferences prefs) throws Exception {
        importPushedFile(context, prefs);
        if (!configured(prefs)) return null;
        Settings s = Settings.fromJson(prefs.getString("url", ""), prefs.getString("token", ""),
                prefs.getString("settings", "{}"));
        String body;
        try {
            body = get(s.url + "/api/states", s.token);
        } catch (IOException e) {
            // The board may have a new address after a router power cut: look for Home Assistant on the network.
            String found = rediscover(context, prefs, s);
            if (found == null) throw e;
            s = Settings.fromJson(found, s.token, prefs.getString("settings", "{}"));
            body = get(s.url + "/api/states", s.token);
        }
        PowerData d = from(new JSONArray(body), s);
        prefs.edit().putString("reading", d.toJson()).putLong("time", System.currentTimeMillis()).apply();
        return d;
    }

    private static final long REDISCOVER_MS = 2 * 60 * 1000;

    /**
     * Finds Home Assistant by its own zeroconf announcement (_home-assistant._tcp, what the companion apps use) when
     * the stored address stops answering. A server only counts when it accepts this token; its address is then
     * stored. At most once every two minutes. Returns the new base url, or null.
     */
    private static String rediscover(Context context, SharedPreferences prefs, Settings s) {
        long now = System.currentTimeMillis();
        long last = prefs.getLong("rediscover_at", 0);
        if (now - last >= 0 && now - last < REDISCOVER_MS) return null;
        prefs.edit().putLong("rediscover_at", now).apply();
        List<String> candidates = HomeAssistantFinder.find(context, 8_000);
        String scheme = s.url.startsWith("https://") ? "https://" : "http://";
        for (String hostPort : candidates) {
            String url = scheme + hostPort;
            if (url.equals(s.url)) continue;
            try {
                get(url + "/api/", s.token);
                prefs.edit().putString("url", url).apply();
                Log.i(TAG, "Home Assistant moved: " + s.url + " -> " + url);
                return url;
            } catch (Exception e) {
                Log.i(TAG, "not this Home Assistant: " + url + " (" + e + ")");
            }
        }
        Log.w(TAG, "Home Assistant not found on the network (" + candidates.size() + " announced)");
        return null;
    }

    /** Switches a breaker on or off through Home Assistant (worker threads only); throws when it refuses. */
    static void setSwitch(SharedPreferences prefs, String entityId, boolean on) throws Exception {
        if (!configured(prefs)) throw new IllegalStateException("not configured");
        if (!entityId.matches("switch\\.[a-z0-9_]+")) throw new IllegalArgumentException("not a switch: " + entityId);
        String url = prefs.getString("url", "") + "/api/services/switch/" + (on ? "turn_on" : "turn_off");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5_000);
        c.setReadTimeout(15_000);
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer " + prefs.getString("token", ""));
        c.setRequestProperty("Content-Type", "application/json");
        try {
            byte[] body = new JSONObject().put("entity_id", entityId).toString().getBytes(StandardCharsets.UTF_8);
            c.getOutputStream().write(body);
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            Log.i(TAG, "switched " + entityId + (on ? " on" : " off"));
        } finally {
            c.disconnect();
        }
    }

    /** Moves a pushed settings file into private storage and deletes it. */
    private static synchronized void importPushedFile(Context context, SharedPreferences prefs) {
        File dir = Config.dir(context);
        if (dir == null) return;
        File f = new File(dir, FILE_NAME);
        if (!f.isFile()) return;
        try {
            if (f.length() > 16 * 1024) throw new IOException("file larger than 16 KB");
            String json;
            try (InputStream in = new FileInputStream(f)) {
                json = read(in, 16 * 1024);
            }
            Settings s = Settings.parse(json);
            SharedPreferences.Editor e = prefs.edit().clear();
            if (s != null) {
                e.putString("url", s.url).putString("token", s.token).putString("settings", s.toJson());
                Log.i(TAG, "Home Assistant config taken in: " + s.url + ", " + s.labels.size() + " labels, "
                        + s.hide.size() + " hidden, " + s.mains.size() + " mains");
            } else {
                Log.i(TAG, "Home Assistant config cleared");
            }
            e.commit();
        } catch (Exception ex) {
            Log.w(TAG, "pushed " + FILE_NAME + " refused: " + ex);
        } finally {
            if (!f.delete()) Log.w(TAG, "could not delete the pushed " + FILE_NAME);
        }
    }

    private static String get(String url, String token) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5_000);
        c.setReadTimeout(10_000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Accept", "application/json");
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode() + " for " + url);
            try (InputStream in = c.getInputStream()) {
                return read(in, 2 * 1024 * 1024);
            }
        } finally {
            c.disconnect();
        }
    }

    private static String read(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) > 0) {
            buf.write(chunk, 0, n);
            if (buf.size() > limit) throw new IOException("larger than " + limit + " bytes");
        }
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    /** The pushed file's settings, or null for an empty url or token (the settings cleared). */
    static final class Settings {
        final String url, token;
        /** switch entity id → short name. */
        final Map<String, String> labels;
        final Set<String> hide;
        /** Breakers that measure a whole supply: their power is the total. */
        final Set<String> mains;

        private Settings(String url, String token, Map<String, String> labels, Set<String> hide, Set<String> mains) {
            this.url = url;
            this.token = token;
            this.labels = labels;
            this.hide = hide;
            this.mains = mains;
        }

        static Settings parse(String json) throws Exception {
            JSONObject o = new JSONObject(json);
            String url = o.optString("url", "").trim();
            while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
            String token = o.optString("token", "").trim();
            if (url.isEmpty() || token.isEmpty()) return null;
            if (!url.startsWith("http://") && !url.startsWith("https://")) throw new IllegalArgumentException("url must start with http:// or https://");
            if (!token.matches("[A-Za-z0-9._-]+")) throw new IllegalArgumentException("token has characters a Home Assistant token never has");
            return new Settings(url, token, labels(o.optJSONObject("labels")), ids("hide", o.optJSONArray("hide")),
                    ids("mains", o.optJSONArray("mains")));
        }

        /** The labels, hide and mains lists as kept in private storage (url and token are kept apart). */
        String toJson() throws Exception {
            JSONArray l = new JSONArray();
            for (Map.Entry<String, String> e : labels.entrySet()) l.put(new JSONArray().put(e.getKey()).put(e.getValue()));
            return new JSONObject().put("labels", l).put("hide", new JSONArray(hide)).put("mains", new JSONArray(mains))
                    .toString();
        }

        static Settings fromJson(String url, String token, String json) throws Exception {
            JSONObject o = new JSONObject(json);
            Map<String, String> labels = new LinkedHashMap<>();
            JSONArray l = o.optJSONArray("labels");
            if (l != null) for (int i = 0; i < l.length(); i++) labels.put(l.getJSONArray(i).getString(0), l.getJSONArray(i).getString(1));
            return new Settings(url, token, labels, ids("hide", o.optJSONArray("hide")), ids("mains", o.optJSONArray("mains")));
        }

        private static Map<String, String> labels(JSONObject o) {
            Map<String, String> labels = new LinkedHashMap<>();
            if (o == null) return labels;
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String id = it.next();
                String label = o.optString(id, "").trim();
                if (!id.matches("switch\\.[a-z0-9_]+")) throw new IllegalArgumentException("labels: not a switch entity id: " + id);
                if (label.isEmpty() || label.length() > MAX_LABEL) throw new IllegalArgumentException("labels: 1 to " + MAX_LABEL + " characters: " + id);
                labels.put(id, label);
            }
            return labels;
        }

        private static Set<String> ids(String key, JSONArray a) {
            Set<String> ids = new HashSet<>();
            if (a == null) return ids;
            for (int i = 0; i < a.length(); i++) {
                String id = a.optString(i, "").trim();
                if (!id.matches("switch\\.[a-z0-9_]+")) throw new IllegalArgumentException(key + ": not a switch entity id: " + id);
                ids.add(id);
            }
            return ids;
        }
    }
}
