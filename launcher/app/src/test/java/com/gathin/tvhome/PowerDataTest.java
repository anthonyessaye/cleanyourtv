package com.gathin.tvhome;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Local addition: the breaker box data behind the Home power lines and the Power screen. */
public class PowerDataTest {
    private static final String URL = "{\"url\": \"http://192.168.1.10:8123/\", \"token\": \"eyJ.a-b_c\"";
    private static final String GEN_MAINS = URL + ", \"mains\": [\"switch.gen_4\"]}";

    private static JSONObject state(String id, String value, String name) throws Exception {
        JSONObject o = new JSONObject().put("entity_id", id).put("state", value);
        if (name != null) o.put("attributes", new JSONObject().put("friendly_name", name));
        return o;
    }

    /** A breaker as SonoffLAN reports it: the switch and its power, voltage and current sensors. */
    private static void breaker(JSONArray a, String object, String name, String on, String watts, String volts,
                                String amps) throws Exception {
        a.put(state("switch." + object, on, name));
        a.put(state("sensor." + object + "_power", watts, name + " Power"));
        a.put(state("sensor." + object + "_voltage", volts, name + " Voltage"));
        a.put(state("sensor." + object + "_current", amps, name + " Current"));
    }

    private static JSONArray house(String genState, String genWatts) throws Exception {
        JSONArray a = new JSONArray();
        breaker(a, "washer_1", "Washer", "on", "8.82", "225.3", "0.13");
        breaker(a, "ac_2", "AirCon", "off", "0", "227.18", "0");
        breaker(a, "lines_3", "Lights", "on", "287.63", "226.56", "1.3");
        breaker(a, "water_5", "Heater", "unavailable", "unavailable", "unavailable", "unavailable");
        breaker(a, "gen_4", "Mains", genState, genWatts, "220.4", "1.9");
        a.put(state("switch.light_6", "unavailable", "Living Room Light"));   // no power sensor: not a breaker
        a.put(state("sensor.sun_next_dawn", "2026-12-02T03:58:00+00:00", null));
        return a;
    }

    private static List<String> labels(List<PowerData.Breaker> bs) {
        List<String> l = new ArrayList<>();
        for (PowerData.Breaker b : bs) l.add(b.label + " " + PowerData.reading(b));
        return l;
    }

    @Test public void theMainsReadingIsTheTotalAndTheSource() throws Exception {
        PowerData d = PowerData.from(house("on", "435.73"), PowerData.Settings.parse(GEN_MAINS));
        assertEquals("436 W", d.totalText());
        assertEquals("Mains", d.source);
        assertEquals(220.4, d.volts, 0.001);
        assertEquals(1.9, d.amps, 0.001);
        assertEquals("1.90 A", d.totalAmpsText());
        assertEquals("⚡ 1.90 A · Mains", TopPower.pillText(d));
    }

    @Test public void breakersAreBusiestFirstThenOffThenOffline() throws Exception {
        PowerData d = PowerData.from(house("on", "435.73"), PowerData.Settings.parse(GEN_MAINS));
        assertEquals(java.util.Arrays.asList("Lights 1.30 A", "Washer 0.13 A", "AirCon off",
                "Heater offline"), labels(d.circuits));
        assertEquals(Collections.singletonList("Mains 1.90 A"), labels(d.mains));
    }

    @Test public void mainsWithoutAReadingFallsBackToAnEstimate() throws Exception {
        PowerData d = PowerData.from(house("unavailable", "unavailable"), PowerData.Settings.parse(GEN_MAINS));
        assertEquals("≈ 296 W", d.totalText());
        assertNull(d.source);
        assertTrue(d.estimate);
        assertEquals("⚡ ≈ 1.43 A", TopPower.pillText(d));
    }

    @Test public void withoutMainsTheTotalIsTheSum() throws Exception {
        PowerData d = PowerData.from(house("on", "435.73"), PowerData.Settings.parse(URL + "}"));
        assertEquals("732 W", d.totalText());
        assertEquals("3.33 A", d.totalAmpsText());
        assertFalse(d.estimate);
        assertEquals(5, d.circuits.size());
    }

    @Test public void labelsAndHide() throws Exception {
        PowerData d = PowerData.from(house("on", "435.73"), PowerData.Settings.parse(URL
                + ", \"labels\": {\"switch.lines_3\": \"Lines\", \"switch.gen_4\": \"Generator\"},"
                + " \"hide\": [\"switch.ac_2\"], \"mains\": [\"switch.gen_4\"]}"));
        assertEquals("⚡ 1.90 A · Generator", TopPower.pillText(d));
        assertEquals(java.util.Arrays.asList("Lines 1.30 A", "Washer 0.13 A", "Heater offline"),
                labels(d.circuits));
    }

    @Test public void aBreakerAddedLaterShowsUp() throws Exception {
        JSONArray a = house("on", "2500");
        breaker(a, "oven_7", "Oven", "on", "2100", "226", "9.3");
        PowerData d = PowerData.from(a, PowerData.Settings.parse(GEN_MAINS));
        assertEquals("2.50 kW", d.totalText());
        assertEquals("Oven 9.30 A", labels(d.circuits).get(0));
    }

    @Test public void noBreakersIsEmpty() throws Exception {
        JSONArray a = new JSONArray().put(state("switch.light_6", "on", "Light"));
        assertTrue(PowerData.from(a, PowerData.Settings.parse(URL + "}")).isEmpty());
    }

    @Test public void theReadingSurvivesTheCache() throws Exception {
        PowerData d = PowerData.from(house("on", "435.73"), PowerData.Settings.parse(GEN_MAINS));
        PowerData back = PowerData.fromJson(d.toJson());
        assertEquals(d.totalText(), back.totalText());
        assertEquals(d.source, back.source);
        assertEquals(labels(d.circuits), labels(back.circuits));
        assertEquals(labels(d.mains), labels(back.mains));
    }

    @Test public void aBreakerWithoutACurrentSensorReadsInWatts() throws Exception {
        JSONArray a = new JSONArray();
        a.put(state("switch.plug_8", "on", "Plug"));
        a.put(state("sensor.plug_8_power", "60", "Plug Power"));
        PowerData d = PowerData.from(a, PowerData.Settings.parse(URL + "}"));
        assertEquals("Plug 60 W", labels(d.circuits).get(0));
        assertEquals("60 W", d.totalAmpsText());
    }

    @Test public void aStaleReadingSaysHowOld() {
        assertEquals("⚡ No data · 12 min", TopPower.staleText(12 * 60_000 + 5_000));
        assertEquals("⚡ No data · 3 h", TopPower.staleText(3 * 3_600_000L + 60_000));
    }

    @Test public void amps() {
        assertEquals("0.13 A", PowerData.amps(0.126));
        assertEquals("12.4 A", PowerData.amps(12.43));
    }

    @Test public void watts() {
        assertEquals("850 W", PowerData.watts(850.4));
        assertEquals("2.41 kW", PowerData.watts(2412.7));
        assertEquals("12.5 kW", PowerData.watts(12500));
    }

    @Test public void settingsSurviveStorage() throws Exception {
        PowerData.Settings s = PowerData.Settings.parse(URL + ", \"labels\": {\"switch.gen_4\": \"Gen\"},"
                + " \"hide\": [\"switch.ac_2\"], \"mains\": [\"switch.gen_4\"]}");
        assertEquals("http://192.168.1.10:8123", s.url);
        PowerData.Settings back = PowerData.Settings.fromJson(s.url, s.token, s.toJson());
        assertEquals(s.labels, back.labels);
        assertEquals(s.hide, back.hide);
        assertEquals(s.mains, back.mains);
    }

    @Test public void anEmptyUrlOrTokenClearsTheSettings() throws Exception {
        assertNull(PowerData.Settings.parse("{\"url\": \"\", \"token\": \"x\"}"));
        assertNull(PowerData.Settings.parse("{}"));
    }

    @Test public void badInputIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> PowerData.Settings.parse("{\"url\": \"ftp://x\", \"token\": \"t\"}"));
        assertThrows(IllegalArgumentException.class, () -> PowerData.Settings.parse("{\"url\": \"http://x\", \"token\": \"t t\"}"));
        assertThrows(IllegalArgumentException.class, () -> PowerData.Settings.parse(
                "{\"url\": \"http://x\", \"token\": \"t\", \"labels\": {\"sensor.x\": \"X\"}}"));
        assertThrows(IllegalArgumentException.class, () -> PowerData.Settings.parse(
                "{\"url\": \"http://x\", \"token\": \"t\", \"labels\": {\"switch.x\": \"A name far too long\"}}"));
        assertThrows(IllegalArgumentException.class, () -> PowerData.Settings.parse(
                "{\"url\": \"http://x\", \"token\": \"t\", \"hide\": [\"../api\"]}"));
    }

    @Test public void theConfigFileIsAllowedThroughThemeProvider() {
        assertEquals(PowerData.FILE_NAME, ThemeFiles.path(Collections.singletonList(PowerData.FILE_NAME)));
    }
}
