package com.cinefile.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** MCP over streamable HTTP, on this computer only. Needs the bearer token on every request. */
public final class McpServer implements AutoCloseable {
    public interface Tools {
        JsonArray list();

        /** Completes with MCP content; fails with a message for the client. Cancelled if the client goes away. */
        CompletableFuture<JsonArray> call(String name, JsonObject args);
    }

    // 2026-07-28 and later drop the handshake. A plain 400 tells those clients to fall back to initialize.
    private static final List<String> VERSIONS = List.of("2025-11-25", "2025-06-18");
    private static final int MAX_BODY = 1 << 20;

    private final HttpServer http;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final byte[] auth;
    private final Tools tools;
    private final String version;
    private final Duration keepAlive, limit;

    public McpServer(int port, String token, String version, Tools tools) throws IOException {
        // Claude Code drops a silent call after 5 minutes
        this(port, token, version, tools, Duration.ofSeconds(10), Duration.ofMinutes(4));
    }

    McpServer(int port, String token, String version, Tools tools, Duration keepAlive, Duration limit) throws IOException {
        if (token.isBlank()) throw new IllegalArgumentException("token");
        this.auth = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        this.version = version;
        this.tools = tools;
        this.keepAlive = keepAlive;
        this.limit = limit;
        http = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), port), 0);
        http.createContext("/", this::handle);
        http.setExecutor(threads);
        http.start();
    }

    public int port() {
        return http.getAddress().getPort();
    }

    @Override
    public void close() {
        http.stop(0);
        threads.shutdownNow();
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            // browsers send Origin; MCP clients on this computer don't
            if (ex.getRequestHeaders().containsKey("Origin")) {
                send(ex, 403, "Browser requests are not allowed");
                return;
            }
            String given = ex.getRequestHeaders().getFirst("Authorization");
            if (given == null || !MessageDigest.isEqual(auth, given.getBytes(StandardCharsets.UTF_8))) {
                send(ex, 401, "Missing or wrong token");
                return;
            }
            if (!ex.getRequestURI().getPath().equals("/mcp")) {
                send(ex, 404, "Not found");
                return;
            }
            if (!ex.getRequestMethod().equals("POST")) {
                ex.getResponseHeaders().set("Allow", "POST");
                send(ex, 405, "Use POST");
                return;
            }
            String asked = ex.getRequestHeaders().getFirst("MCP-Protocol-Version");
            if (asked != null && !VERSIONS.contains(asked)) {
                send(ex, 400, "Unsupported protocol version");
                return;
            }
            byte[] body = ex.getRequestBody().readNBytes(MAX_BODY + 1);
            if (body.length > MAX_BODY) {
                send(ex, 413, "Request too large");
                return;
            }
            JsonObject msg;
            String method;
            JsonObject params;
            try {
                msg = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                method = msg.get("method").getAsString();
                params = msg.has("params") ? msg.getAsJsonObject("params") : new JsonObject();
            } catch (RuntimeException e) {
                send(ex, 400, "Not a JSON-RPC request");
                return;
            }
            JsonElement id = msg.get("id");
            if (id == null) {
                ex.sendResponseHeaders(202, -1);
                return;
            }
            switch (method) {
                case "initialize" -> json(ex, result(id, initialize(params)));
                case "ping" -> json(ex, result(id, new JsonObject()));
                case "tools/list" -> {
                    JsonObject r = new JsonObject();
                    r.add("tools", tools.list());
                    json(ex, result(id, r));
                }
                case "tools/call" -> {
                    String name;
                    JsonObject args;
                    try {
                        name = params.get("name").getAsString();
                        args = params.has("arguments") ? params.getAsJsonObject("arguments") : new JsonObject();
                    } catch (RuntimeException e) {
                        json(ex, error(id, -32602, "Invalid tool call"));
                        return;
                    }
                    call(ex, id, name, args);
                }
                default -> json(ex, error(id, -32601, "Method not found"));
            }
        }
    }

    private JsonObject initialize(JsonObject params) {
        JsonElement asked = params.get("protocolVersion");
        JsonObject info = new JsonObject();
        info.addProperty("name", "cinefile");
        info.addProperty("version", version);
        JsonObject caps = new JsonObject();
        caps.add("tools", new JsonObject());
        JsonObject r = new JsonObject();
        r.addProperty("protocolVersion", asked != null && asked.isJsonPrimitive() && VERSIONS.contains(asked.getAsString())
            ? asked.getAsString() : VERSIONS.get(0));
        r.add("capabilities", caps);
        r.add("serverInfo", info);
        r.addProperty("instructions", ShotDirector.INSTRUCTIONS);
        return r;
    }

    /** Streams the reply: clients allow little time for a response to start, and previews are slow. */
    private void call(HttpExchange ex, JsonElement id, String name, JsonObject args) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        CompletableFuture<JsonArray> f = tools.call(name, args);
        try {
            long end = System.nanoTime() + limit.toNanos();
            JsonObject r = new JsonObject();
            while (true) {
                out.write(":\n\n".getBytes(StandardCharsets.UTF_8)); // also how we notice the client has gone
                out.flush();
                try {
                    r.add("content", f.get(Math.max(1, Math.min(keepAlive.toNanos(), end - System.nanoTime())), TimeUnit.NANOSECONDS));
                    break;
                } catch (TimeoutException e) {
                    if (System.nanoTime() < end) continue;
                    fail(r, "Timed out. Try a shorter shot, or fewer calls at once");
                    break;
                } catch (ExecutionException e) {
                    fail(r, String.valueOf(e.getCause().getMessage()));
                    break;
                } catch (CancellationException e) {
                    fail(r, "Cancelled");
                    break;
                }
            }
            out.write(("event: message\ndata: " + result(id, r) + "\n\n").getBytes(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // the server is closing
        } finally {
            f.cancel(false);
        }
    }

    private static void fail(JsonObject r, String text) {
        r.add("content", ShotDirector.text(text));
        r.addProperty("isError", true);
    }

    private static JsonObject reply(JsonElement id) {
        JsonObject o = new JsonObject();
        o.addProperty("jsonrpc", "2.0");
        o.add("id", id);
        return o;
    }

    private static JsonObject result(JsonElement id, JsonObject result) {
        JsonObject o = reply(id);
        o.add("result", result);
        return o;
    }

    private static JsonObject error(JsonElement id, int code, String text) {
        JsonObject e = new JsonObject();
        e.addProperty("code", code);
        e.addProperty("message", text);
        JsonObject o = reply(id);
        o.add("error", e);
        return o;
    }

    private static void json(HttpExchange ex, JsonObject o) throws IOException {
        send(ex, 200, "application/json", o.toString());
    }

    private static void send(HttpExchange ex, int code, String text) throws IOException {
        send(ex, code, "text/plain; charset=utf-8", text);
    }

    private static void send(HttpExchange ex, int code, String type, String text) throws IOException {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
    }
}
