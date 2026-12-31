package com.cinefile.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The MCP tools: lets a client look for, preview and place shots in one open replay.
 * Runs one tool at a time, one driver interaction per tick. Client thread only.
 */
public final class ShotDirector {
    static final int MIN_TICKS = 20, MAX_TICKS = 60 * 20, MAX_VARIANT = 99, MAX_WINDOWS = 60, MAX_LISTED = 200;
    private static final double MAX_COORD = 3e7;

    public static final String INSTRUCTIONS = """
        Direct camera shots in the Flashback replay that is open in Minecraft. Start with get_replay_info, then \
        list_windows to find active moments. Preview each shot and look at its three screenshots before you place it. \
        If a preview fails its checks, change the style, focus level, variant, camera or time and preview again. \
        Shots must not overlap. When all shots are placed, call finish_scene once. \
        Times are in ticks: 20 ticks are 1 second. Previews move the replay and take a while, so run one at a time.""";

    private static final String CAMERA = """
        {"type":"object","properties":{"x":{"type":"number"},"y":{"type":"number","description":"Height of the lens"},\
        "z":{"type":"number"},"yaw":{"type":"number","description":"Degrees. 0 faces +Z, 90 faces -X, 180 faces -Z, 270 faces +X"},\
        "pitch":{"type":"number","description":"Degrees. -90 looks straight up, 90 straight down"}},\
        "required":["x","y","z","yaw","pitch"]}""";

    private static final String TOOLS = """
        [{"name":"get_replay_info","description":"Length, players, teleports, dimension changes, used tick ranges, FOV, \
        camera styles, focus levels and the player's settings for the open replay.",
        "inputSchema":{"type":"object","properties":{}},"annotations":{"readOnlyHint":true}},
        {"name":"list_windows","description":"Free time windows spread over the replay, best activity in each stretch, \
        with where the player starts and ends.",
        "inputSchema":{"type":"object","properties":{
        "player":{"type":"string","description":"Player UUID, or auto for every player. Defaults to the player's setting"},
        "clip_seconds":{"type":"number","minimum":1,"maximum":60},
        "from_tick":{"type":"integer"},"to_tick":{"type":"integer"},
        "limit":{"type":"integer","minimum":1,"maximum":60,"description":"Default 20"}}},"annotations":{"readOnlyHint":true}},
        {"name":"preview_shot","description":"Checks a shot in the live world and returns the verdict, the camera, \
        screenshots at its start, middle and end, and a shot_id. Give either style, or both start_camera and end_camera. \
        The screenshots also come back when a check fails. Nothing is added to the timeline.",
        "inputSchema":{"type":"object","properties":{
        "start_tick":{"type":"integer"},"end_tick":{"type":"integer","description":"1 to 60 seconds after start_tick"},
        "player":{"type":"string","description":"UUID of the player to film. Defaults to the player's setting, or the recording player"},
        "style":{"type":"string","enum":[STYLES]},
        "focus_level":{"type":"string","enum":["center","eye","high","low","style"],"description":"With style: height the camera sits and aims at"},
        "variant":{"type":"integer","minimum":0,"maximum":99,"description":"With style: 0 is the preset, higher numbers vary distance, height, side and direction"},
        "start_camera":CAMERA,"end_camera":CAMERA},"required":["start_tick","end_tick"]}},
        {"name":"place_shot","description":"Adds a previewed shot that passed its checks to the timeline. One undo step.",
        "inputSchema":{"type":"object","properties":{"shot_id":{"type":"string"}},"required":["shot_id"]}},
        {"name":"finish_scene","description":"Fills the gaps between placed shots as the player's settings say, and sets the \
        export range if none is set. Call it after the last shot is placed.",
        "inputSchema":{"type":"object","properties":{}}}]""";

    private record Shot(CameraClip clip, Verdict verdict) {}

    private final ReplayDriver d;
    private final Trajectory t;
    private final CineFileConfig cfg;
    private final Map<String, Shot> shots = new HashMap<>();
    private final List<CameraClip> placed = new ArrayList<>();
    // current preview
    private CameraClip clip;
    private Object handle;
    private ClipVerifier verifier;
    private Verdict verdict;
    private FrameCapture capture;
    private JsonArray ready;

    public ShotDirector(ReplayDriver d, Trajectory t, CineFileConfig cfg) {
        this.d = d;
        this.t = t;
        this.cfg = cfg;
    }

    public static JsonArray tools() {
        String styles = String.join(",", Styles.all().stream().map(s -> '"' + s.id() + '"').toList());
        return JsonParser.parseString(TOOLS.replace("STYLES", styles).replace("CAMERA", CAMERA)).getAsJsonArray();
    }

    /** Begins a tool. Throws IllegalArgumentException with a message for the client if it can't run. */
    public void start(String tool, JsonObject args) {
        cancel();
        ready = switch (tool) {
            case "get_replay_info" -> text(info());
            case "list_windows" -> text(windows(args));
            case "preview_shot" -> {
                preview(args);
                yield null;
            }
            case "place_shot" -> text(place(args));
            case "finish_scene" -> text(finish());
            default -> throw new IllegalArgumentException("Unknown tool '" + tool + "'");
        };
    }

    /** Advances the tool; its MCP content once it is done, else null. */
    public JsonArray tick() {
        if (ready != null) {
            JsonArray r = ready;
            ready = null;
            return r;
        }
        if (handle == null) throw new IllegalStateException("No tool is running");
        try {
            if (verdict == null) {
                verdict = verifier.step(d);
                if (verdict != null) d.status("Taking screenshots");
                return null;
            }
            // a replay that never reached a tick would hang the screenshots too
            if (verdict != Verdict.TIMEOUT && !capture.step(d)) return null;
        } catch (RuntimeException e) {
            cancel();
            throw e;
        }
        String id = "shot-" + (shots.size() + 1);
        shots.put(id, new Shot(clip, verdict));
        JsonObject o = new JsonObject();
        o.addProperty("shot_id", id);
        o.addProperty("passed", verdict == Verdict.OK);
        o.addProperty("verdict", verdict.name());
        o.addProperty("start_tick", clip.startTick());
        o.addProperty("end_tick", clip.endTick());
        o.add("start_camera", camera(clip.a()));
        o.add("end_camera", camera(clip.b()));
        List<byte[]> frames = verdict == Verdict.TIMEOUT ? null : capture.frames();
        o.addProperty("screenshots", frames == null ? "unavailable" : "start, middle, end");
        cancel();
        JsonArray out = text(o);
        if (frames != null) {
            for (byte[] png : frames) {
                JsonObject image = new JsonObject();
                image.addProperty("type", "image");
                image.addProperty("data", Base64.getEncoder().encodeToString(png));
                image.addProperty("mimeType", "image/png");
                out.add(image);
            }
        }
        return out;
    }

    /** Stops the current tool and removes its temporary track. */
    public void cancel() {
        Object h = handle;
        handle = null;
        verdict = null;
        ready = null;
        if (h != null) d.discardCandidate(h);
    }

    public static JsonArray text(String s) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "text");
        o.addProperty("text", s);
        JsonArray a = new JsonArray();
        a.add(o);
        return a;
    }

    private static JsonArray text(JsonObject o) {
        return text(o.toString());
    }

    private JsonObject info() {
        JsonObject o = new JsonObject();
        o.addProperty("ticks_per_second", 20);
        o.addProperty("total_ticks", t.totalTicks());
        o.addProperty("recording_player", t.playerUuid());
        JsonArray players = new JsonArray();
        for (Trajectory p : t.players()) {
            if (p.poses().isEmpty()) continue;
            JsonObject j = new JsonObject();
            j.addProperty("uuid", p.playerUuid());
            j.addProperty("first_tick", p.poses().firstKey());
            j.addProperty("last_tick", p.poses().lastKey());
            j.add("teleports", ticks(p.cuts()));
            j.add("dimension_changes", ticks(p.dimensionChanges()));
            j.add("absent_or_back", ticks(p.presenceBreaks()));
            players.add(j);
        }
        o.add("players", players);
        JsonArray used = new JsonArray();
        for (int[] r : d.occupiedRanges()) {
            JsonArray a = new JsonArray();
            a.add(r[0]);
            a.add(r[1]);
            used.add(a);
        }
        o.add("used_ranges", used);
        o.addProperty("vertical_fov", d.fovDegrees());
        JsonObject styles = new JsonObject();
        for (Style s : Styles.all()) styles.addProperty(s.id(), s.description());
        o.add("styles", styles);
        JsonObject settings = new JsonObject();
        settings.addProperty("project", cfg.project);
        settings.addProperty("clip_seconds", cfg.clipLengthS);
        settings.addProperty("total_seconds", cfg.durationS);
        settings.addProperty("style", cfg.styleId);
        settings.addProperty("focus_level", cfg.focusLevel.name().toLowerCase(Locale.ROOT));
        settings.addProperty("focus_player", cfg.focusPlayer);
        settings.addProperty("fill_gaps_with", cfg.gapFill.name().toLowerCase(Locale.ROOT));
        o.add("settings", settings);
        return o;
    }

    private static JsonArray ticks(List<Integer> l) {
        JsonArray a = new JsonArray();
        l.stream().limit(MAX_LISTED).forEach(a::add);
        return a;
    }

    private JsonObject windows(JsonObject args) {
        double secs = number(args, "clip_seconds", Math.min(cfg.clipLengthS, 60), 1, 60);
        int from = integer(args, "from_tick", 0, 0, Integer.MAX_VALUE);
        int to = integer(args, "to_tick", Integer.MAX_VALUE, 0, Integer.MAX_VALUE);
        int limit = integer(args, "limit", 20, 1, MAX_WINDOWS);
        String id = string(args, "player", cfg.focusPlayer);
        List<Trajectory> subjects = "auto".equalsIgnoreCase(id) ? t.players() : List.of(subject(id));
        List<int[]> used = d.occupiedRanges();
        List<Candidate> all = new ArrayList<>();
        List<Trajectory> who = new ArrayList<>();
        for (Trajectory p : subjects) {
            for (Candidate c : Candidates.windows(p, (int) Math.round(secs * 20), 500, cfg.rejectCuts, cfg.rejectDimensionChanges)) {
                if (c.start() < from || c.end() > to || overlapsAny(used, c.start(), c.end())) continue;
                all.add(c);
                who.add(p);
            }
        }
        List<Integer> picked = new ArrayList<>();
        for (List<Integer> slice : Candidates.slices(all, limit)) if (!slice.isEmpty()) picked.add(slice.get(0));
        picked.sort(Comparator.comparingInt(i -> all.get(i).start()));
        JsonArray list = new JsonArray();
        for (int i : picked) {
            Candidate c = all.get(i);
            Trajectory p = who.get(i);
            JsonObject j = new JsonObject();
            j.addProperty("start_tick", c.start());
            j.addProperty("end_tick", c.end());
            j.addProperty("activity", round(c.score()));
            j.addProperty("player", p.playerUuid());
            j.add("player_start", pose(p.sample(c.start())));
            j.add("player_end", pose(p.sample(c.end())));
            list.add(j);
        }
        JsonObject o = new JsonObject();
        o.add("windows", list);
        return o;
    }

    private void preview(JsonObject args) {
        int start = integer(args, "start_tick", null, 0, t.totalTicks());
        int end = integer(args, "end_tick", null, 0, t.totalTicks());
        if (end - start < MIN_TICKS || end - start > MAX_TICKS) {
            throw new IllegalArgumentException("A shot must last " + MIN_TICKS + " to " + MAX_TICKS + " ticks");
        }
        String id = string(args, "player", cfg.focusPlayer);
        Trajectory p = "auto".equalsIgnoreCase(id) ? t : subject(id);
        if (p.poses().subMap(start, true, end, true).isEmpty() || p.sample(start) == null
                || p.presenceBreaks().stream().anyMatch(b -> b > start && b <= end)) {
            throw new IllegalArgumentException("That player isn't in the replay for all of ticks " + start + "-" + end);
        }
        if (overlapsAny(d.occupiedRanges(), start, end)) {
            throw new IllegalArgumentException("Ticks " + start + "-" + end + " overlap something already on the timeline");
        }
        boolean free = has(args, "start_camera") || has(args, "end_camera");
        if (free == has(args, "style")) {
            throw new IllegalArgumentException("Give either style, or both start_camera and end_camera");
        }
        clip = free ? freeClip(args, start, end) : presetClip(args, p, start, end);
        verdict = null;
        capture = FrameCapture.of(clip);
        handle = d.showCandidate(clip);
        verifier = new ClipVerifier(p, clip, handle, cfg);
        d.status("Checking a " + clip.styleId() + " shot");
    }

    private static CameraClip freeClip(JsonObject args, int start, int end) {
        CameraKey a = key(args, "start_camera", start), b = key(args, "end_camera", end);
        // turn the short way round
        b = new CameraKey(end, b.x(), b.y(), b.z(), a.yaw() + CameraSynth.wrapDegrees(b.yaw() - a.yaw()), b.pitch());
        return new CameraClip(start, end, a, b, 0, "custom");
    }

    private CameraClip presetClip(JsonObject args, Trajectory p, int start, int end) {
        String id = string(args, "style", null);
        Style style = Styles.all().stream().filter(s -> s.id().equals(id)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unknown style '" + id + "'"));
        FocusLevel level;
        try {
            level = has(args, "focus_level") ? FocusLevel.valueOf(string(args, "focus_level", null).toUpperCase(Locale.ROOT)) : cfg.focusLevel;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown focus_level");
        }
        level = level.candidates().get(0); // auto means the first level
        int variant = integer(args, "variant", 0, 0, MAX_VARIANT);
        int per = Styles.clipsPerTry(style, 1);
        return CameraSynth.synthesizeAll(p, start, end, Styles.variant(style, variant / per, start), 0, level, d.fovDegrees()).get(variant % per);
    }

    private JsonObject place(JsonObject args) {
        String id = string(args, "shot_id", null);
        Shot s = shots.get(id);
        if (s == null) throw new IllegalArgumentException("Unknown shot_id '" + id + "'. Preview the shot first");
        if (s.verdict() != Verdict.OK) throw new IllegalArgumentException(id + " failed its checks: " + s.verdict());
        CameraClip k = s.clip();
        if (overlapsAny(d.occupiedRanges(), k.startTick(), k.endTick())) {
            throw new IllegalArgumentException(id + " overlaps something already on the timeline");
        }
        d.commitCandidate(d.showCandidate(k), k);
        placed.remove(k); // placed before, then undone
        placed.add(k);
        JsonObject o = new JsonObject();
        o.addProperty("placed", id);
        o.addProperty("shots_placed", onTimeline(d.occupiedRanges()).size());
        return o;
    }

    private JsonObject finish() {
        List<int[]> used = d.occupiedRanges();
        List<CameraClip> mine = onTimeline(used);
        if (mine.isEmpty()) throw new IllegalArgumentException("No shots from this session are on the timeline");
        List<int[]> others = used.stream().filter(r -> mine.stream().noneMatch(k -> same(k, r))).toList();
        JsonObject o = new JsonObject();
        o.addProperty("shots", mine.size());
        o.addProperty("gaps_filled", AutoCreateJob.finishScene(d, mine, others, cfg.gapFill));
        return o;
    }

    /** Placed shots the player hasn't undone, moved or deleted since. */
    private List<CameraClip> onTimeline(List<int[]> used) {
        return placed.stream().filter(k -> used.stream().anyMatch(r -> same(k, r))).toList();
    }

    private static boolean same(CameraClip k, int[] r) {
        return k.startTick() == r[0] && k.endTick() == r[1];
    }

    private static boolean overlapsAny(List<int[]> used, int a, int b) {
        return used.stream().anyMatch(r -> AutoCreateJob.overlaps(a, b, r[0], r[1]));
    }

    private Trajectory subject(String id) {
        Trajectory p = t.player(id.toLowerCase(Locale.ROOT));
        if (p == null) throw new IllegalArgumentException("Player " + id + " isn't in this replay");
        return p;
    }

    private static JsonObject camera(CameraKey k) {
        return vector(k.x(), k.y(), k.z(), k.yaw(), k.pitch());
    }

    private static JsonObject pose(Pose p) {
        return vector(p.x(), p.y(), p.z(), p.yaw(), p.pitch());
    }

    private static JsonObject vector(double x, double y, double z, double yaw, double pitch) {
        JsonObject o = new JsonObject();
        o.addProperty("x", round(x));
        o.addProperty("y", round(y));
        o.addProperty("z", round(z));
        o.addProperty("yaw", round(yaw));
        o.addProperty("pitch", round(pitch));
        return o;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private static CameraKey key(JsonObject args, String name, int tick) {
        if (!has(args, name) || !args.get(name).isJsonObject()) throw new IllegalArgumentException(name + " must be an object");
        JsonObject o = args.getAsJsonObject(name);
        return new CameraKey(tick, number(o, "x", null, -MAX_COORD, MAX_COORD), number(o, "y", null, -MAX_COORD, MAX_COORD),
            number(o, "z", null, -MAX_COORD, MAX_COORD), number(o, "yaw", null, -360, 360), number(o, "pitch", null, -90, 90));
    }

    private static boolean has(JsonObject o, String name) {
        return o.has(name) && !o.get(name).isJsonNull();
    }

    private static String string(JsonObject o, String name, String fallback) {
        if (!has(o, name) && fallback != null) return fallback;
        JsonElement e = o.get(name);
        if (e == null || !e.isJsonPrimitive()) throw new IllegalArgumentException(name + " must be text");
        return e.getAsString();
    }

    private static double number(JsonObject o, String name, Double fallback, double min, double max) {
        if (!has(o, name) && fallback != null) return fallback;
        JsonElement e = o.get(name);
        double v = Double.NaN;
        try {
            if (e != null && e.isJsonPrimitive()) v = e.getAsDouble();
        } catch (NumberFormatException ignored) {
            // reported below
        }
        if (!(v >= min && v <= max)) throw new IllegalArgumentException(name + " must be a number from " + min + " to " + max);
        return v;
    }

    private static int integer(JsonObject o, String name, Integer fallback, int min, int max) {
        double v = number(o, name, fallback == null ? null : (double) fallback, min, max);
        if (v != Math.rint(v)) throw new IllegalArgumentException(name + " must be a whole number");
        return (int) v;
    }
}
