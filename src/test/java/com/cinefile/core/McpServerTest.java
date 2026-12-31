package com.cinefile.core;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class McpServerTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private BiFunction<String, JsonObject, CompletableFuture<JsonArray>> onCall =
        (n, a) -> CompletableFuture.completedFuture(ShotDirector.text(n + a));
    private McpServer server;

    @BeforeEach
    void start() throws Exception {
        server = new McpServer(0, "tok", "1.0", new McpServer.Tools() {
            public JsonArray list() { return ShotDirector.tools(); }
            public CompletableFuture<JsonArray> call(String name, JsonObject args) { return onCall.apply(name, args); }
        }, Duration.ofMillis(20), Duration.ofMillis(400));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private HttpRequest.Builder request(String body) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer tok").header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private HttpResponse<String> send(HttpRequest.Builder r) throws Exception {
        return http.send(r.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String rpc(String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"" + method + "\",\"params\":" + params + "}";
    }

    private JsonObject result(String method, String params) throws Exception {
        HttpResponse<String> r = send(request(rpc(method, params)));
        assertEquals(200, r.statusCode());
        String b = r.body();
        if (method.equals("tools/call")) {
            assertEquals("text/event-stream", r.headers().firstValue("Content-Type").orElseThrow());
            b = b.substring(b.indexOf("data: ") + 6);
        }
        JsonObject o = JsonParser.parseString(b.trim()).getAsJsonObject();
        assertEquals(7, o.get("id").getAsInt());
        return o.getAsJsonObject("result");
    }

    @Test
    void refusesMissingOrWrongTokenAndBrowsers() throws Exception {
        String ping = rpc("ping", "{}");
        assertEquals(401, send(request(ping).setHeader("Authorization", "Bearer nope")).statusCode());
        assertEquals(401, send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/mcp"))
            .POST(HttpRequest.BodyPublishers.ofString(ping))).statusCode());
        assertEquals(403, send(request(ping).header("Origin", "http://localhost")).statusCode());
        assertEquals(200, send(request(ping)).statusCode());
        assertThrows(IllegalArgumentException.class, () -> new McpServer(0, "", "1", null));
    }

    @Test
    void handshake() throws Exception {
        JsonObject r = result("initialize", "{\"protocolVersion\":\"2025-06-18\"}");
        assertEquals("2025-06-18", r.get("protocolVersion").getAsString());
        assertTrue(r.getAsJsonObject("capabilities").has("tools"));
        assertEquals("2025-11-25", result("initialize", "{\"protocolVersion\":\"2099-01-01\"}").get("protocolVersion").getAsString());
        HttpResponse<String> n = send(request("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
        assertEquals(202, n.statusCode());
        assertEquals("", n.body());
    }

    @Test
    void newerProtocolGetsPlain400ToFallBack() throws Exception {
        HttpResponse<String> r = send(request(rpc("tools/list", "{}")).header("MCP-Protocol-Version", "2026-07-28"));
        assertEquals(400, r.statusCode());
        assertFalse(r.body().startsWith("{"));
        assertEquals(200, send(request(rpc("tools/list", "{}")).header("MCP-Protocol-Version", "2025-11-25")).statusCode());
    }

    @Test
    void listsAndCallsTools() throws Exception {
        assertEquals(5, result("tools/list", "{}").getAsJsonArray("tools").size());
        JsonObject r = result("tools/call", "{\"name\":\"x\",\"arguments\":{\"a\":1}}");
        assertEquals("x{\"a\":1}", r.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString());
        assertFalse(r.has("isError"));
    }

    @Test
    void toolFailureIsReportedToTheModel() throws Exception {
        onCall = (n, a) -> CompletableFuture.failedFuture(new IllegalArgumentException("Open a replay"));
        JsonObject r = result("tools/call", "{\"name\":\"x\"}");
        assertTrue(r.get("isError").getAsBoolean());
        assertTrue(r.toString().contains("Open a replay"));
    }

    @Test
    void slowCallIsKeptAliveThenAnswered() throws Exception {
        onCall = (n, a) -> new CompletableFuture<JsonArray>().completeOnTimeout(ShotDirector.text("late"), 150, TimeUnit.MILLISECONDS);
        assertTrue(result("tools/call", "{\"name\":\"x\"}").toString().contains("late"));
    }

    @Test
    void stuckCallTimesOutAndIsCancelled() throws Exception {
        CompletableFuture<JsonArray> f = new CompletableFuture<>();
        onCall = (n, a) -> f;
        assertTrue(result("tools/call", "{\"name\":\"x\"}").get("isError").getAsBoolean());
        assertTrue(f.isCancelled());
    }

    @Test
    void callIsCancelledWhenTheClientLeaves() throws Exception {
        server.close();
        CompletableFuture<JsonArray> f = new CompletableFuture<>();
        server = new McpServer(0, "tok", "1.0", new McpServer.Tools() {
            public JsonArray list() { return new JsonArray(); }
            public CompletableFuture<JsonArray> call(String name, JsonObject args) { return f; }
        }, Duration.ofMillis(20), Duration.ofMinutes(1));
        byte[] body = rpc("tools/call", "{\"name\":\"x\"}").getBytes(StandardCharsets.UTF_8);
        try (Socket s = new Socket("127.0.0.1", server.port())) {
            s.getOutputStream().write(("POST /mcp HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer tok\r\nContent-Length: "
                + body.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().write(body);
            InputStream in = s.getInputStream();
            assertTrue(in.read() >= 0); // headers arrive before the tool is done
            assertFalse(f.isDone());
        }
        assertThrows(java.util.concurrent.CancellationException.class, () -> f.get(10, TimeUnit.SECONDS));
    }

    @Test
    void badRequests() throws Exception {
        assertEquals(400, send(request("nope")).statusCode());
        assertEquals(400, send(request("[]")).statusCode());
        assertEquals(413, send(request("x".repeat((1 << 20) + 1))).statusCode());
        assertEquals(405, send(request("").GET()).statusCode());
        assertTrue(send(request(rpc("nope", "{}"))).body().contains("-32601"));
        assertTrue(send(request(rpc("tools/call", "{}"))).body().contains("-32602"));
        assertEquals(404, send(request("{}").uri(URI.create("http://127.0.0.1:" + server.port() + "/mcp/x"))).statusCode());
    }
}
