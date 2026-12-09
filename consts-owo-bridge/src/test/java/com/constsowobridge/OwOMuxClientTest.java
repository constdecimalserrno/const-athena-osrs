package com.constsowobridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class OwOMuxClientTest
{
    @Test
    public void parseSessionIdHandlesJsonRpcResultTopLevelAndNestedShapes()
    {
        assertEquals(OptionalLong.of(19L),
            OwOMuxClient.parseSessionId("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"session_id\":19}}"));
        assertEquals(OptionalLong.of(19L),
            OwOMuxClient.parseSessionId("{\"session_id\":19,\"adopted\":true}"));
        assertEquals(OptionalLong.of(42L),
            OwOMuxClient.parseSessionId("{\"session_id\":\"42\"}"));
        assertEquals(OptionalLong.of(7L),
            OwOMuxClient.parseSessionId("{\"data\":{\"session_id\":7}}"));
        assertFalse(OwOMuxClient.parseSessionId("").isPresent());
        assertFalse(OwOMuxClient.parseSessionId("not-json").isPresent());
        assertFalse(OwOMuxClient.parseSessionId("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32000,\"message\":\"denied\"}}").isPresent());
        assertFalse(OwOMuxClient.parseSessionId("{\"session_id\":0}").isPresent());
    }

    @Test
    public void parseAdoptSessionIdAcceptsPositiveLongAndIgnoresInvalidValues()
    {
        assertEquals(Long.valueOf(42L), OwOMuxClient.parseAdoptSessionId("42"));
        assertEquals(Long.valueOf(19L), OwOMuxClient.parseAdoptSessionId("  19  "));
        assertNull(OwOMuxClient.parseAdoptSessionId(null));
        assertNull(OwOMuxClient.parseAdoptSessionId(""));
        assertNull(OwOMuxClient.parseAdoptSessionId("   "));
        assertNull(OwOMuxClient.parseAdoptSessionId("abc"));
        assertNull(OwOMuxClient.parseAdoptSessionId("12x"));
        assertNull(OwOMuxClient.parseAdoptSessionId("0"));
        assertNull(OwOMuxClient.parseAdoptSessionId("-5"));
    }

    @Test
    public void buildRegisterRequestIncludesOptionalWindowKeyFolderAndAdoptOnlyWhenPresent()
    {
        JsonObject plain = parse(OwOMuxClient.buildRegisterRequest("OSRS", "", 1234L, null, null));
        assertEquals("2.0", plain.get("jsonrpc").getAsString());
        assertEquals("ctl/call", plain.get("method").getAsString());
        JsonObject plainParams = plain.getAsJsonObject("params");
        assertEquals("register_external_app_session", plainParams.get("name").getAsString());
        JsonObject plainArgs = plainParams.getAsJsonObject("arguments");
        assertEquals("OSRS", plainArgs.get("title").getAsString());
        assertEquals("RuneLite", plainArgs.get("app_name").getAsString());
        assertEquals(1234L, plainArgs.get("pid").getAsLong());
        assertFalse(plainArgs.has("folder"));
        assertFalse(plainArgs.has("adopt_session_id"));
        assertFalse(plainArgs.has("window_key"));

        JsonObject secondary = parse(
            OwOMuxClient.buildRegisterRequest("NPC Goblin", "Games", 5678L, null, "consts-models:1"));
        JsonObject secArgs = secondary.getAsJsonObject("params").getAsJsonObject("arguments");
        assertEquals("NPC Goblin", secArgs.get("title").getAsString());
        assertEquals("Games", secArgs.get("folder").getAsString());
        assertEquals("consts-models:1", secArgs.get("window_key").getAsString());
        assertFalse(secArgs.has("adopt_session_id"));

        JsonObject adopted = parse(OwOMuxClient.buildRegisterRequest("  ", "Games", 5678L, 99L, " "));
        JsonObject adoptArgs = adopted.getAsJsonObject("params").getAsJsonObject("arguments");
        assertEquals("OSRS", adoptArgs.get("title").getAsString());
        assertEquals(99L, adoptArgs.get("adopt_session_id").getAsLong());
        assertFalse(adoptArgs.has("window_key"));
    }

    @Test
    public void buildSetStatusFocusReleaseCloseAndWatchStageMatchWireContract()
    {
        JsonObject statusRunning = parse(OwOMuxClient.buildSetStatusRequest(9L, "running", ""));
        JsonObject runningArgs = statusRunning.getAsJsonObject("params").getAsJsonObject("arguments");
        assertEquals("set_session_status", statusRunning.getAsJsonObject("params").get("name").getAsString());
        assertEquals(9L, runningArgs.get("session_id").getAsLong());
        assertEquals("running", runningArgs.get("status").getAsString());
        assertFalse(runningArgs.has("subtitle"));

        JsonObject statusAlert = parse(OwOMuxClient.buildSetStatusRequest(9L, "needs_attention", "Idle"));
        assertEquals("Idle", statusAlert.getAsJsonObject("params").getAsJsonObject("arguments").get("subtitle").getAsString());

        JsonObject focus = parse(OwOMuxClient.buildFocusSessionRequest(12L, true));
        assertEquals("focus_session", focus.getAsJsonObject("params").get("name").getAsString());
        assertEquals(12L, focus.getAsJsonObject("params").getAsJsonObject("arguments").get("session_id").getAsLong());
        assertTrue(focus.getAsJsonObject("params").getAsJsonObject("arguments").get("activate").getAsBoolean());

        JsonObject release = parse(OwOMuxClient.buildReleaseAppRequest(12L));
        assertEquals("release_external_app_session", release.getAsJsonObject("params").get("name").getAsString());
        assertEquals(12L, release.getAsJsonObject("params").getAsJsonObject("arguments").get("session_id").getAsLong());

        JsonObject close = parse(OwOMuxClient.buildCloseSessionRequest(12L));
        assertEquals("close_session", close.getAsJsonObject("params").get("name").getAsString());
        assertEquals(12L, close.getAsJsonObject("params").getAsJsonObject("arguments").get("session_id").getAsLong());

        JsonObject watch = parse(OwOMuxClient.buildWatchStageRequest(12L));
        assertEquals("ctl/watch_stage", watch.get("method").getAsString());
        assertEquals(12L, watch.getAsJsonObject("params").get("session_id").getAsLong());
    }

    @Test
    public void releaseAppUsesReleaseRpcAndFallsBackToCloseOnError()
    {
        Path sock = Paths.get("/tmp/owo-control.sock");

        List<String> supportedCalls = new ArrayList<>();
        OwOMuxClient supportedClient = new OwOMuxClient((socketPath, requestLine, timeoutMs) ->
        {
            supportedCalls.add(parse(requestLine).getAsJsonObject("params").get("name").getAsString());
            return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
        });
        supportedClient.releaseApp(sock, 55L);
        assertEquals(List.of("release_external_app_session"), supportedCalls);

        List<String> legacyCalls = new ArrayList<>();
        OwOMuxClient legacyClient = new OwOMuxClient((socketPath, requestLine, timeoutMs) ->
        {
            String name = parse(requestLine).getAsJsonObject("params").get("name").getAsString();
            legacyCalls.add(name);
            if ("release_external_app_session".equals(name))
            {
                return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32601,\"message\":\"unsupported\"}}");
            }
            return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
        });
        legacyClient.releaseApp(sock, 55L);
        assertEquals(List.of("release_external_app_session", "close_session"), legacyCalls);
    }

    @Test
    public void resolveSocketSupportsOverrideDefaultFallbackAndMissing() throws Exception
    {
        Path tempHome = Files.createTempDirectory("owomux-sock-test");
        try
        {
            Path defaultDir = tempHome.resolve("Library/Application Support/owo/mux");
            Files.createDirectories(defaultDir);
            Path defaultSock = defaultDir.resolve("control.sock");
            Files.writeString(defaultSock, "");

            assertEquals(Optional.of(defaultSock), OwOMuxClient.resolveSocket("", tempHome.toString()));

            Path legacyBin = tempHome.resolve("owo-mux");
            Files.writeString(legacyBin, "#!/bin/sh\n");
            assertTrue(legacyBin.toFile().setExecutable(true));
            assertEquals(Optional.of(defaultSock),
                OwOMuxClient.resolveSocket(legacyBin.toString(), tempHome.toString()));

            Path customSock = tempHome.resolve("custom.sock");
            Files.writeString(customSock, "");
            assertEquals(Optional.of(customSock),
                OwOMuxClient.resolveSocket(customSock.toString(), tempHome.toString()));

            assertFalse(OwOMuxClient.resolveSocket(tempHome.resolve("missing.sock").toString(), tempHome.toString())
                .isPresent());
        }
        finally
        {
            Files.deleteIfExists(tempHome.resolve("custom.sock"));
            Files.deleteIfExists(tempHome.resolve("owo-mux"));
            Files.deleteIfExists(tempHome.resolve("Library/Application Support/owo/mux/control.sock"));
            Files.deleteIfExists(tempHome.resolve("Library/Application Support/owo/mux"));
            Files.deleteIfExists(tempHome.resolve("Library/Application Support/owo"));
            Files.deleteIfExists(tempHome.resolve("Library/Application Support"));
            Files.deleteIfExists(tempHome.resolve("Library"));
            Files.deleteIfExists(tempHome);
        }
    }

    @Test
    public void stageWatcherDeliversImmediateSnapshotAndSignalsDisconnectOnEof() throws Exception
    {
        String json = "{\"session_id\":5,\"selected\":true,\"mux_visible\":true,\"mux_frontmost\":true,"
            + "\"native_fullscreen\":false,\"x\":10,\"y\":20,\"width\":800,\"height\":600}\n";
        BufferedReader reader = new BufferedReader(new StringReader(json));
        CountDownLatch snapshotLatch = new CountDownLatch(1);
        CountDownLatch disconnectLatch = new CountDownLatch(1);
        AtomicReference<StageDockController.StageSnapshot> received = new AtomicReference<>();

        OwOMuxClient.StageWatcher watcher = OwOMuxClient.createWatchStageForStream(
            reader,
            reader,
            snapshot ->
            {
                received.set(snapshot);
                snapshotLatch.countDown();
            },
            disconnectLatch::countDown);
        watcher.start();

        assertTrue("expected immediate snapshot", snapshotLatch.await(2, TimeUnit.SECONDS));
        assertEquals(5L, received.get().getSessionId());
        assertEquals(800, received.get().getWidth());
        assertTrue("expected disconnect callback on EOF", disconnectLatch.await(2, TimeUnit.SECONDS));
        watcher.close();
    }

    @Test
    public void stageWatcherCloseUnblocksWithoutCallingDisconnect() throws Exception
    {
        PipedWriter pipe = new PipedWriter();
        PipedReader reader = new PipedReader(pipe);
        CountDownLatch disconnectLatch = new CountDownLatch(1);

        OwOMuxClient.StageWatcher watcher = OwOMuxClient.createWatchStageForStream(
            new BufferedReader(reader),
            () ->
            {
                reader.close();
                pipe.close();
            },
            snapshot -> {},
            disconnectLatch::countDown);
        watcher.start();
        watcher.close();

        assertFalse("clean close should not trigger disconnect", disconnectLatch.await(150, TimeUnit.MILLISECONDS));
    }

    @Test
    public void unixDomainSocketRoundTripsJsonRpcOnMacOs() throws Exception
    {
        assumeTrue(UnixDomainSocket.isSupported());

        Path tempDir = Files.createTempDirectory("owomux-uds");
        Path sockPath = tempDir.resolve("c.sock");
        Process server = new ProcessBuilder(
            "python3", "-I", "-c",
            "import os, socket, sys\n"
                + "p = sys.argv[1]\n"
                + "s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)\n"
                + "s.bind(p)\n"
                + "s.listen(1)\n"
                + "sys.stdout.write('READY\\n'); sys.stdout.flush()\n"
                + "conn, _ = s.accept()\n"
                + "data = b''\n"
                + "while b'\\n' not in data:\n"
                + "    chunk = conn.recv(4096)\n"
                + "    if not chunk: break\n"
                + "    data += chunk\n"
                + "conn.sendall(b'{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"session_id\":123}}\\n')\n"
                + "conn.close(); s.close()\n",
            sockPath.toString()).start();
        try
        {
            BufferedReader serverOut = new BufferedReader(
                new java.io.InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("READY", serverOut.readLine());

            OwOMuxClient liveClient = new OwOMuxClient();
            OptionalLong sid = liveClient.registerApp(sockPath, "NPC Goblin", "Games", 4242L, null, "consts-models:1");
            assertEquals(OptionalLong.of(123L), sid);
        }
        finally
        {
            server.destroyForcibly();
            server.waitFor(2, TimeUnit.SECONDS);
            Files.deleteIfExists(sockPath);
            Files.deleteIfExists(tempDir);
        }
    }

    private static JsonObject parse(String json)
    {
        return new JsonParser().parse(json).getAsJsonObject();
    }
}
