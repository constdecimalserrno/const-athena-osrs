package com.osrs.owomux;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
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
    public void parseSessionIdHandlesTopLevelAndNestedShapes()
    {
        assertEquals(OptionalLong.of(19L), OwOMuxClient.parseSessionId("{\"session_id\":19}"));
        assertEquals(OptionalLong.of(42L), OwOMuxClient.parseSessionId("{\"session_id\":\"42\"}"));
        assertEquals(OptionalLong.of(7L), OwOMuxClient.parseSessionId("{\"data\":{\"session_id\":7}}"));
        assertFalse(OwOMuxClient.parseSessionId("").isPresent());
        assertFalse(OwOMuxClient.parseSessionId("not-json").isPresent());
        assertFalse(OwOMuxClient.parseSessionId("{\"error\":{\"code\":\"offline\"}}").isPresent());
        assertFalse(OwOMuxClient.parseSessionId("{\"session_id\":0}").isPresent());
    }

    @Test
    public void buildRegisterArgsIncludesOptionalFolderOnlyWhenPresent()
    {
        List<String> withoutFolder = OwOMuxClient.buildRegisterArgs("/bin/owo-mux", "OSRS", "", 1234L);
        assertEquals(List.of(
            "/bin/owo-mux", "ctl", "session", "register-app",
            "--title", "OSRS",
            "--app-name", "RuneLite",
            "--pid", "1234"), withoutFolder);

        List<String> withFolder = OwOMuxClient.buildRegisterArgs("/bin/owo-mux", "  ", "Games", 5678L);
        assertEquals(List.of(
            "/bin/owo-mux", "ctl", "session", "register-app",
            "--title", "OSRS",
            "--app-name", "RuneLite",
            "--pid", "5678",
            "--folder", "Games"), withFolder);
    }

    @Test
    public void buildSetStatusArgsOmitsEmptySubtitle()
    {
        List<String> running = OwOMuxClient.buildSetStatusArgs("/bin/owo-mux", 9L, "running", "");
        assertEquals(List.of(
            "/bin/owo-mux", "ctl", "session", "set-status",
            "--id", "9",
            "--status", "running"), running);

        List<String> attention = OwOMuxClient.buildSetStatusArgs("/bin/owo-mux", 9L, "needs_attention", "Idle");
        assertEquals(List.of(
            "/bin/owo-mux", "ctl", "session", "set-status",
            "--id", "9",
            "--status", "needs_attention",
            "--subtitle", "Idle"), attention);
    }

    @Test
    public void buildWatchStageAndCloseArgsMatchProtocol()
    {
        assertEquals(
            List.of("/bin/owo-mux", "ctl", "session", "watch-stage", "--id", "12"),
            OwOMuxClient.buildWatchStageArgs("/bin/owo-mux", 12L));
        assertEquals(
            List.of("/bin/owo-mux", "ctl", "sessions", "close", "12"),
            OwOMuxClient.buildCloseArgs("/bin/owo-mux", 12L));
    }

    @Test
    public void resolveBinaryUsesOverrideThenPathAndGracefullyHandlesMissing() throws Exception
    {
        Path tempDir = Files.createTempDirectory("owomux-bin-test");
        try
        {
            Path fakeBin = tempDir.resolve("owo-mux");
            Files.writeString(fakeBin, "#!/bin/sh\n");
            assertTrue(fakeBin.toFile().setExecutable(true));

            Optional<Path> viaOverride = OwOMuxClient.resolveBinary(fakeBin.toString(), "", "");
            assertEquals(Optional.of(fakeBin), viaOverride);

            Optional<Path> viaPath = OwOMuxClient.resolveBinary("", tempDir.toString(), "");
            assertEquals(Optional.of(fakeBin), viaPath);

            Optional<Path> missingOverride = OwOMuxClient.resolveBinary(tempDir.resolve("missing").toString(), "", "");
            assertFalse(missingOverride.isPresent());
        }
        finally
        {
            Files.deleteIfExists(tempDir.resolve("owo-mux"));
            Files.deleteIfExists(tempDir);
        }
    }

    @Test
    public void stageWatcherDeliversImmediateSnapshotAndSignalsDisconnectOnEof() throws Exception
    {
        String json = "{\"session_id\":5,\"selected\":true,\"mux_visible\":true,\"mux_frontmost\":true,"
            + "\"native_fullscreen\":false,\"x\":10,\"y\":20,\"width\":800,\"height\":600}";
        Process process = new ProcessBuilder("/bin/sh", "-c", "printf '%s\\n' '" + json + "'").start();
        CountDownLatch snapshotLatch = new CountDownLatch(1);
        CountDownLatch disconnectLatch = new CountDownLatch(1);
        AtomicReference<StageDockController.StageSnapshot> received = new AtomicReference<>();

        OwOMuxClient.StageWatcher watcher = OwOMuxClient.createWatchStageForProcess(
            process,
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
    public void stageWatcherCloseTerminatesChildProcessWithoutCallingDisconnect() throws Exception
    {
        Process process = new ProcessBuilder("/bin/sh", "-c", "sleep 30").start();
        CountDownLatch disconnectLatch = new CountDownLatch(1);

        OwOMuxClient.StageWatcher watcher = OwOMuxClient.createWatchStageForProcess(
            process,
            snapshot -> {},
            disconnectLatch::countDown);
        watcher.start();
        watcher.close();

        assertFalse("child process should be terminated on close", process.isAlive());
        assertFalse("clean close should not trigger reconnect", disconnectLatch.await(150, TimeUnit.MILLISECONDS));
    }
}
