package com.cinefile.core;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ShotDirectorTest {
    private static final String PRESET = "{\"start_tick\":100,\"end_tick\":200,\"style\":\"locked-dolly\"}";
    private FakeDriver d;
    private CineFileConfig cfg;
    private ShotDirector s;

    @BeforeEach
    void setUp() throws Exception {
        d = new FakeDriver();
        cfg = new CineFileConfig();
        cfg.clipLengthS = 5;
        s = new ShotDirector(d, AutoCreateJobTest.traj(1000), cfg);
    }

    private JsonArray run(String tool, String args) {
        s.start(tool, JsonParser.parseString(args).getAsJsonObject());
        for (int i = 0; i < 5000; i++) {
            JsonArray r = s.tick();
            if (r != null) return r;
        }
        return fail("tool did not finish");
    }

    private JsonObject json(String tool, String args) {
        return body(run(tool, args));
    }

    private static JsonObject body(JsonArray content) {
        return JsonParser.parseString(content.get(0).getAsJsonObject().get("text").getAsString()).getAsJsonObject();
    }

    private String error(String tool, String args) {
        return assertThrows(IllegalArgumentException.class, () -> run(tool, args)).getMessage();
    }

    /** The fake driver doesn't track what it commits. */
    private String place(String previewArgs) {
        String id = json("preview_shot", previewArgs).get("shot_id").getAsString();
        run("place_shot", "{\"shot_id\":\"" + id + "\"}");
        CameraClip k = d.committed.getLast();
        d.occupied.add(new int[] {k.startTick(), k.endTick()});
        return id;
    }

    @Test
    void toolListIsValidAndEveryToolIsKnown() {
        for (JsonElement e : ShotDirector.tools()) {
            JsonObject o = e.getAsJsonObject();
            assertEquals("object", o.getAsJsonObject("inputSchema").get("type").getAsString());
            try {
                s.start(o.get("name").getAsString(), new JsonObject());
            } catch (IllegalArgumentException x) {
                assertFalse(x.getMessage().startsWith("Unknown tool"), x.getMessage());
            }
        }
        assertTrue(error("nope", "{}").startsWith("Unknown tool"));
    }

    @Test
    void infoDescribesReplayAndSettings() {
        d.occupied.add(new int[] {5, 9});
        JsonObject o = json("get_replay_info", "{}");
        assertEquals(1000, o.get("total_ticks").getAsInt());
        assertEquals(1, o.getAsJsonArray("players").size());
        assertEquals("[[5,9]]", o.getAsJsonArray("used_ranges").toString());
        assertEquals(7, o.getAsJsonObject("styles").size());
        assertEquals(5, o.getAsJsonObject("settings").get("clip_seconds").getAsDouble());
        cfg.apiKey = "sk-secret";
        cfg.mcpToken = "tok-secret";
        assertFalse(json("get_replay_info", "{}").toString().contains("secret"));
    }

    @Test
    void windowsAreFreeOrderedAndLimited() {
        d.occupied.add(new int[] {300, 500});
        JsonArray w = json("list_windows", "{\"limit\":5,\"from_tick\":50}").getAsJsonArray("windows");
        assertTrue(w.size() > 1 && w.size() <= 5);
        int last = -1;
        for (JsonElement e : w) {
            int a = e.getAsJsonObject().get("start_tick").getAsInt(), b = e.getAsJsonObject().get("end_tick").getAsInt();
            assertEquals(100, b - a);
            assertTrue(a >= 50 && a > last && (b < 300 || a > 500));
            last = a;
        }
        assertEquals(0, json("list_windows", "{\"from_tick\":300,\"to_tick\":500}").getAsJsonArray("windows").size());
    }

    @Test
    void presetPreviewReturnsFramesAndLeavesNoTrack() {
        JsonArray r = run("preview_shot", PRESET);
        assertEquals(4, r.size());
        assertEquals("AQ==", r.get(1).getAsJsonObject().get("data").getAsString());
        assertTrue(body(r).get("passed").getAsBoolean());
        assertEquals(1, d.shown.size());
        assertEquals(d.shown, d.discarded);
        assertTrue(d.committed.isEmpty());
    }

    @Test
    void variantsDiffer() {
        for (String style : List.of("locked-dolly", "straight-dolly", "top-down")) {
            d.shown.clear();
            for (int v = 0; v < 4; v++) {
                run("preview_shot", "{\"start_tick\":100,\"end_tick\":200,\"style\":\"" + style + "\",\"variant\":" + v + "}");
            }
            assertEquals(4, d.shown.stream().distinct().count(), style);
        }
    }

    @Test
    void freeCameraUsesGivenKeysAndTurnsTheShortWay() {
        cfg.rejectOffscreenPlayer = false;
        String id = place("""
            {"start_tick":100,"end_tick":160,"start_camera":{"x":1,"y":70,"z":2,"yaw":350,"pitch":10},
             "end_camera":{"x":3,"y":71,"z":4,"yaw":10,"pitch":-5}}""");
        assertEquals("shot-1", id);
        CameraClip k = d.committed.getFirst();
        assertEquals(new CameraKey(100, 1, 70, 2, 350, 10), k.a());
        assertEquals(new CameraKey(160, 3, 71, 4, 370, -5), k.b());
    }

    @Test
    void failedShotStillShowsFramesButCannotBePlaced() {
        d.blocked = (a, b) -> true;
        JsonArray r = run("preview_shot", PRESET);
        assertEquals(4, r.size());
        assertFalse(body(r).get("passed").getAsBoolean());
        assertEquals("BLOCK_CLIP", body(r).get("verdict").getAsString());
        assertTrue(error("place_shot", "{\"shot_id\":\"shot-1\"}").contains("BLOCK_CLIP"));
        assertTrue(d.committed.isEmpty());
    }

    @Test
    void stuckReplayReportsTimeoutWithoutFrames() {
        d.neverAtTick = true;
        JsonArray r = run("preview_shot", PRESET);
        assertEquals(1, r.size());
        assertEquals("TIMEOUT", body(r).get("verdict").getAsString());
        assertEquals(0, d.captures);
    }

    @Test
    void failedScreenshotStillReportsVerdict() {
        d.png = n -> null;
        JsonArray r = run("preview_shot", PRESET);
        assertEquals(1, r.size());
        assertEquals("unavailable", body(r).get("screenshots").getAsString());
        assertTrue(body(r).get("passed").getAsBoolean());
    }

    @Test
    void overlappingAndUnknownShotsAreRefused() {
        place(PRESET);
        assertTrue(error("place_shot", "{\"shot_id\":\"shot-1\"}").contains("overlaps"));
        assertTrue(error("preview_shot", PRESET).contains("overlap"));
        assertTrue(error("place_shot", "{\"shot_id\":\"shot-9\"}").contains("Unknown shot_id"));
        assertTrue(error("place_shot", "{}").contains("shot_id"));
        assertEquals(1, d.committed.size());
    }

    @Test
    void badInputIsRefusedBeforeAnythingIsShown() {
        String cam = "{\"x\":0,\"y\":0,\"z\":0,\"yaw\":0,\"pitch\":0}";
        for (String a : List.of("{}", "{\"start_tick\":100,\"end_tick\":110,\"style\":\"top-down\"}",
            "{\"start_tick\":-5,\"end_tick\":100,\"style\":\"top-down\"}",
            "{\"start_tick\":0,\"end_tick\":5000,\"style\":\"top-down\"}",
            "{\"start_tick\":0.5,\"end_tick\":100,\"style\":\"top-down\"}",
            "{\"start_tick\":\"x\",\"end_tick\":100,\"style\":\"top-down\"}",
            "{\"start_tick\":0,\"end_tick\":100}",
            "{\"start_tick\":0,\"end_tick\":100,\"style\":\"auto\"}",
            "{\"start_tick\":0,\"end_tick\":100,\"style\":\"top-down\",\"focus_level\":\"x\"}",
            "{\"start_tick\":0,\"end_tick\":100,\"style\":\"top-down\",\"variant\":100}",
            "{\"start_tick\":0,\"end_tick\":100,\"style\":\"top-down\",\"player\":\"x\"}",
            "{\"start_tick\":0,\"end_tick\":100,\"start_camera\":" + cam + "}",
            "{\"start_tick\":0,\"end_tick\":100,\"style\":\"top-down\",\"start_camera\":" + cam + ",\"end_camera\":" + cam + "}",
            "{\"start_tick\":0,\"end_tick\":100,\"start_camera\":" + cam + ",\"end_camera\":" + cam.replace("\"pitch\":0", "\"pitch\":91") + "}",
            "{\"start_tick\":0,\"end_tick\":100,\"start_camera\":" + cam + ",\"end_camera\":" + cam.replace("\"x\":0", "\"x\":\"NaN\"") + "}")) {
            error("preview_shot", a);
        }
        assertTrue(d.shown.isEmpty());
    }

    @Test
    void cancelRemovesTheTemporaryTrack() {
        s.start("preview_shot", JsonParser.parseString(PRESET).getAsJsonObject());
        s.tick();
        s.cancel();
        assertEquals(d.shown, d.discarded);
        s.cancel();
        assertEquals(1, d.discarded.size());
        assertTrue(run("preview_shot", PRESET).size() > 1);
    }

    @Test
    void driverFailureRemovesTheTemporaryTrack() {
        d.clips = (a, b) -> { throw new IllegalStateException("boom"); };
        assertThrows(IllegalStateException.class, () -> run("preview_shot", PRESET));
        assertEquals(d.shown, d.discarded);
    }

    @Test
    void finishFillsGapsOnceAndIgnoresUndoneShots() {
        assertTrue(error("finish_scene", "{}").contains("No shots"));
        place(PRESET);
        place("{\"start_tick\":300,\"end_tick\":400,\"style\":\"locked-dolly\"}");
        place("{\"start_tick\":600,\"end_tick\":700,\"style\":\"locked-dolly\"}");
        d.occupied.removeLast(); // the player undid the third shot
        JsonObject r = json("finish_scene", "{}");
        assertEquals(2, r.get("shots").getAsInt());
        assertEquals(1, r.get("gaps_filled").getAsInt());
        assertArrayEquals(new int[] {200, 300}, d.gaps.getFirst());
        assertArrayEquals(new int[] {100, 400}, d.exportRanges.getFirst());
        d.occupied.add(d.gaps.getFirst());
        assertEquals(0, json("finish_scene", "{}").get("gaps_filled").getAsInt());
    }
}
