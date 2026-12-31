package com.cinefile.mod;

import com.cinefile.core.CineFileConfig;
import com.cinefile.core.McpServer;
import com.cinefile.core.ShotDirector;
import com.cinefile.core.Trajectory;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.moulberry.flashback.Flashback;
import com.moulberry.flashback.playback.ReplayServer;
import com.moulberry.flashback.state.EditorState;
import com.moulberry.flashback.state.EditorStateManager;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.fabricmc.loader.api.FabricLoader;

/** Runs the MCP server and hands its tool calls to the live editor, one at a time on the client tick. */
public final class McpController {
    private record Call(String tool, JsonObject args, CompletableFuture<JsonArray> result) {}

    private static final ConcurrentLinkedQueue<Call> QUEUE = new ConcurrentLinkedQueue<>();
    private static McpServer server;
    private static int port;
    private static String token = "";
    private static String error;

    private static Call current;
    private static boolean started;
    // the open replay; shot ids live as long as this does
    private static ReplayServer replay;
    private static EditorState state;
    private static double teleport;
    private static CompletableFuture<Trajectory> parse;
    private static LiveReplayDriver driver;
    private static ShotDirector director;

    private McpController() {}

    /** Starts, stops or moves the server to match the settings. */
    public static void apply() {
        CineFileConfig cfg = CineFileClient.config();
        if (server != null && cfg.mcpEnabled && port == cfg.mcpPort && token.equals(cfg.mcpToken)) return;
        stop();
        if (!cfg.mcpEnabled) return;
        if (cfg.mcpToken.isBlank()) {
            cfg.mcpToken = newToken();
            try {
                cfg.save(CineFileClient.configPath());
            } catch (IOException e) {
                CineFileClient.LOGGER.warn("Unable to save CineFile settings: {}", e.toString());
            }
        }
        port = cfg.mcpPort;
        token = cfg.mcpToken;
        String version = FabricLoader.getInstance().getModContainer("cinefile")
            .map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("unknown");
        try {
            server = new McpServer(port, token, version, new McpServer.Tools() {
                @Override
                public JsonArray list() {
                    return ShotDirector.tools();
                }

                @Override
                public CompletableFuture<JsonArray> call(String name, JsonObject args) {
                    CompletableFuture<JsonArray> f = new CompletableFuture<>();
                    QUEUE.add(new Call(name, args, f));
                    return f;
                }
            });
            CineFileClient.LOGGER.info("CineFile: MCP server on 127.0.0.1:{}", port);
        } catch (IOException e) {
            error = "MCP server can't use port " + port;
            CineFileClient.LOGGER.warn("CineFile: {}: {}", error, e.toString());
        }
    }

    public static void stop() {
        cancel();
        if (server != null) server.close();
        server = null;
        error = null;
    }

    static String newToken() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** Terminal command that connects Claude Code to this game. */
    public static String setupCommand(CineFileConfig cfg) {
        return "claude mcp add --scope user --transport http cinefile http://127.0.0.1:" + cfg.mcpPort
            + "/mcp --header \"Authorization: Bearer " + cfg.mcpToken + "\"";
    }

    public static boolean isBusy() {
        return current != null;
    }

    /** Why the server isn't running, or null. */
    public static String error() {
        return error;
    }

    public static String statusLine() {
        return driver == null || driver.status().isEmpty() ? "MCP: reading replay..." : "MCP: " + driver.status();
    }

    /** Stops the running call and any waiting ones. */
    public static void cancel() {
        for (Call c; (c = QUEUE.poll()) != null; ) fail(c, "Cancelled in Minecraft");
        if (current != null) end(new IllegalStateException("Cancelled in Minecraft"));
    }

    public static void tick() {
        if (current == null) {
            // skip calls whose client has already gone
            do current = QUEUE.poll(); while (current != null && current.result().isDone());
            started = false;
            if (current == null) {
                if (replay != null && Flashback.getReplayServer() != replay) close(); // don't keep a closed replay in memory
                return;
            }
        }
        try {
            if (current.result().isDone()) {
                end(null);
                return;
            }
            open();
            if (director == null) return;
            if (!started) {
                started = true;
                director.start(current.tool(), current.args());
            }
            JsonArray content = director.tick();
            if (content == null) return;
            current.result().complete(content);
            current = null;
        } catch (IllegalArgumentException | IllegalStateException e) {
            CineFileClient.LOGGER.info("CineFile: MCP {} refused: {}", current.tool(), e.getMessage());
            end(e);
        } catch (RuntimeException e) {
            CineFileClient.LOGGER.error("CineFile: MCP tool failed", e);
            end(new IllegalStateException("CineFile hit an error: see the Minecraft log"));
        }
    }

    /** Makes the director for the open replay; it stays null while the replay is being read. */
    private static void open() {
        ReplayServer s = Flashback.getReplayServer();
        EditorState e = EditorStateManager.getCurrent();
        if (s != replay || e != state || teleport != CineFileClient.config().teleportBlocks) {
            boolean lost = started;
            close();
            if (lost) throw new IllegalStateException("The replay changed. Start again with get_replay_info");
        }
        if (s == null || e == null) throw new IllegalStateException("Open a Flashback replay in Minecraft first");
        if (Flashback.isExporting()) throw new IllegalStateException("Flashback is exporting. Try again when it is done");
        if (AutoCreateController.isRunning()) throw new IllegalStateException("Auto Create is running. Try again when it is done");
        if (director != null) return;
        if (parse == null) {
            replay = s;
            state = e;
            teleport = CineFileClient.config().teleportBlocks;
            parse = AutoCreateController.parseReplay(s, teleport);
        }
        if (!parse.isDone()) return;
        Trajectory t;
        try {
            t = parse.join();
        } catch (CompletionException ex) {
            CineFileClient.LOGGER.error("CineFile: could not read replay", ex);
            parse = null;
            throw new IllegalStateException("Could not read this replay");
        }
        driver = new LiveReplayDriver(state, replay, CineFileClient.config());
        director = new ShotDirector(driver, t, CineFileClient.config());
    }

    private static void close() {
        stopTool();
        replay = null;
        state = null;
        parse = null;
        driver = null;
        director = null;
        teleport = CineFileClient.config().teleportBlocks;
    }

    private static void stopTool() {
        if (director == null) return;
        try {
            director.cancel();
        } catch (RuntimeException e) {
            CineFileClient.LOGGER.warn("CineFile: could not remove a preview", e);
        }
    }

    private static void end(RuntimeException why) {
        stopTool();
        Call c = current;
        current = null;
        if (why != null) fail(c, why.getMessage());
    }

    private static void fail(Call c, String text) {
        c.result().completeExceptionally(new IllegalStateException(text));
    }
}
