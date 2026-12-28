package com.constsowobridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.Rectangle;
import java.awt.event.WindowEvent;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.JFrame;
import net.runelite.client.ui.ContainableFrame;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ViewerWindowDockManagerTest
{
    private ScheduledExecutorService executor;

    @Before
    public void setUp()
    {
        executor = Executors.newSingleThreadScheduledExecutor();
    }

    @After
    public void tearDown()
    {
        if (executor != null)
        {
            executor.shutdownNow();
        }
    }

    @Test
    public void isViewerFrameMatchesOnlyConstsModelsJFramesAndIgnoresMainFrame()
    {
        JFrame mainFrame = mock(JFrame.class);
        when(mainFrame.getTitle()).thenReturn("consts-Models: Main");
        assertFalse(ViewerWindowDockManager.isViewerFrame(mainFrame, mainFrame));

        ContainableFrame containable = mock(ContainableFrame.class);
        when(containable.getTitle()).thenReturn("consts-Models: Fake");
        assertFalse(ViewerWindowDockManager.isViewerFrame(containable, mainFrame));

        JFrame otherFrame = mock(JFrame.class);
        when(otherFrame.getTitle()).thenReturn("RuneLite");
        assertFalse(ViewerWindowDockManager.isViewerFrame(otherFrame, mainFrame));

        JFrame viewer = mock(JFrame.class);
        when(viewer.getTitle()).thenReturn("consts-Models: NPC Goblin");
        assertTrue(ViewerWindowDockManager.isViewerFrame(viewer, mainFrame));
    }

    @Test
    public void extractSessionTitleStripsPrefixAndFallsBackToModel()
    {
        assertEquals("NPC Goblin", ViewerWindowDockManager.extractSessionTitle("consts-Models: NPC Goblin"));
        assertEquals("Player", ViewerWindowDockManager.extractSessionTitle("consts-Models:   Player  "));
        assertEquals("Model", ViewerWindowDockManager.extractSessionTitle("consts-Models: "));
        assertEquals("Model", ViewerWindowDockManager.extractSessionTitle("consts-Models:"));
        assertEquals("Model", ViewerWindowDockManager.extractSessionTitle(null));
    }

    @Test
    public void windowOpenedRegistersSecondarySessionWithWindowKeyFocusesAndDocksOnSnapshot() throws Exception
    {
        List<JsonObject> rpcCalls = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch focusLatch = new CountDownLatch(1);
        CountDownLatch dockLatch = new CountDownLatch(1);
        AtomicReference<StageDockController.DockAction> lastAction = new AtomicReference<>();

        PipedWriter stagePipe = new PipedWriter();
        PipedReader stageReader = new PipedReader(stagePipe);

        OwOMuxClient client = new OwOMuxClient(
            (socketPath, reqLine, timeoutMs) ->
            {
                JsonObject req = new JsonParser().parse(reqLine).getAsJsonObject();
                rpcCalls.add(req);
                String name = req.getAsJsonObject("params").get("name").getAsString();
                if ("register_external_app_session".equals(name))
                {
                    return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"session_id\":42}}");
                }
                if ("focus_session".equals(name))
                {
                    focusLatch.countDown();
                    return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
                }
                return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
            },
            (socketPath, sessionId, onSnapshot, onDisconnect) ->
                OwOMuxClient.createWatchStageForStream(
                    new BufferedReader(stageReader), stageReader, onSnapshot, onDisconnect));

        Path sock = Paths.get("/tmp/test-owo.sock");
        JFrame mainFrame = mock(JFrame.class);
        JFrame viewerFrame = mock(JFrame.class);
        when(viewerFrame.getTitle()).thenReturn("consts-Models: NPC Goblin");
        when(viewerFrame.isDisplayable()).thenReturn(true);

        ViewerWindowDockManager manager = new ViewerWindowDockManager(
            client,
            () -> executor,
            () -> sock,
            () -> true,
            () -> "Games",
            () -> mainFrame,
            (frame, action) ->
            {
                if (frame == viewerFrame)
                {
                    lastAction.set(action);
                    dockLatch.countDown();
                }
            },
            frame -> {},
            0L);

        manager.onAwtEvent(new WindowEvent(viewerFrame, WindowEvent.WINDOW_OPENED));
        assertTrue("expected focus_session RPC", focusLatch.await(2, TimeUnit.SECONDS));

        JsonObject registerParams = rpcCalls.get(0).getAsJsonObject("params");
        assertEquals("register_external_app_session", registerParams.get("name").getAsString());
        JsonObject regArgs = registerParams.getAsJsonObject("arguments");
        assertEquals("NPC Goblin", regArgs.get("title").getAsString());
        assertEquals("RuneLite", regArgs.get("app_name").getAsString());
        assertEquals("Games", regArgs.get("folder").getAsString());
        assertTrue(regArgs.get("window_key").getAsString().startsWith("consts-models:"));
        assertFalse("secondary viewer must omit adopt_session_id", regArgs.has("adopt_session_id"));

        JsonObject focusParams = rpcCalls.get(1).getAsJsonObject("params");
        assertEquals("focus_session", focusParams.get("name").getAsString());
        assertEquals(42L, focusParams.getAsJsonObject("arguments").get("session_id").getAsLong());

        stagePipe.write("{\"session_id\":42,\"selected\":true,\"mux_visible\":true,\"mux_frontmost\":true,"
            + "\"native_fullscreen\":false,\"x\":100,\"y\":50,\"width\":900,\"height\":700}\n");
        stagePipe.flush();

        assertTrue("expected dock action on stage snapshot", dockLatch.await(2, TimeUnit.SECONDS));
        assertNotNull(lastAction.get());
        assertEquals(StageDockController.DockAction.Kind.DOCK_FRONT, lastAction.get().getKind());
        assertEquals(new Rectangle(100, 50, 900, 700), lastAction.get().getBounds());

        manager.releaseAll(sock, true);
        stagePipe.close();
    }

    @Test
    public void windowClosedReleasesViewerSessionAndStopsWatcher() throws Exception
    {
        CountDownLatch registeredLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        AtomicReference<Long> releasedSessionId = new AtomicReference<>();

        PipedWriter stagePipe = new PipedWriter();
        PipedReader stageReader = new PipedReader(stagePipe);

        OwOMuxClient client = new OwOMuxClient(
            (socketPath, reqLine, timeoutMs) ->
            {
                JsonObject req = new JsonParser().parse(reqLine).getAsJsonObject();
                JsonObject params = req.getAsJsonObject("params");
                String name = params.get("name").getAsString();
                if ("register_external_app_session".equals(name))
                {
                    return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"session_id\":77}}");
                }
                if ("focus_session".equals(name))
                {
                    registeredLatch.countDown();
                    return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
                }
                if ("release_external_app_session".equals(name))
                {
                    releasedSessionId.set(params.getAsJsonObject("arguments").get("session_id").getAsLong());
                    releaseLatch.countDown();
                    return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
                }
                return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
            },
            (socketPath, sessionId, onSnapshot, onDisconnect) ->
                OwOMuxClient.createWatchStageForStream(
                    new BufferedReader(stageReader), stageReader, onSnapshot, onDisconnect));

        Path sock = Paths.get("/tmp/test-owo.sock");
        JFrame viewerFrame = mock(JFrame.class);
        when(viewerFrame.getTitle()).thenReturn("consts-Models: Dragon");
        when(viewerFrame.isDisplayable()).thenReturn(true);

        AtomicBoolean disposed = new AtomicBoolean(false);
        ViewerWindowDockManager manager = new ViewerWindowDockManager(
            client,
            () -> executor,
            () -> sock,
            () -> true,
            () -> "",
            () -> null,
            (frame, action) -> {},
            frame -> disposed.set(true),
            0L);

        manager.onAwtEvent(new WindowEvent(viewerFrame, WindowEvent.WINDOW_OPENED));
        assertTrue(registeredLatch.await(2, TimeUnit.SECONDS));

        manager.onAwtEvent(new WindowEvent(viewerFrame, WindowEvent.WINDOW_CLOSED));
        assertTrue("expected release_external_app_session RPC", releaseLatch.await(2, TimeUnit.SECONDS));
        assertEquals(Long.valueOf(77L), releasedSessionId.get());
        assertFalse("closing viewer window should not double-dispose via watcher EOF", disposed.get());
        stagePipe.close();
    }

    @Test
    public void muxSessionCloseDisposesViewerWhenBridgeConnectedButNotWhenBridgeDisconnected() throws Exception
    {
        CountDownLatch registeredLatch = new CountDownLatch(1);
        CountDownLatch snapshotLatch = new CountDownLatch(1);
        CountDownLatch disposeLatch = new CountDownLatch(1);

        PipedWriter stagePipe = new PipedWriter();
        PipedReader stageReader = new PipedReader(stagePipe);

        OwOMuxClient client = new OwOMuxClient(
            (socketPath, reqLine, timeoutMs) ->
            {
                JsonObject req = new JsonParser().parse(reqLine).getAsJsonObject();
                String name = req.getAsJsonObject("params").get("name").getAsString();
                if ("register_external_app_session".equals(name))
                {
                    return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"session_id\":88}}");
                }
                if ("focus_session".equals(name))
                {
                    registeredLatch.countDown();
                }
                return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
            },
            (socketPath, sessionId, onSnapshot, onDisconnect) ->
                OwOMuxClient.createWatchStageForStream(
                    new BufferedReader(stageReader), stageReader, onSnapshot, onDisconnect));

        AtomicReference<Path> activeSock = new AtomicReference<>(Paths.get("/tmp/test-owo.sock"));
        JFrame viewerFrame = mock(JFrame.class);
        when(viewerFrame.getTitle()).thenReturn("consts-Models: Area");
        when(viewerFrame.isDisplayable()).thenReturn(true);

        ViewerWindowDockManager manager = new ViewerWindowDockManager(
            client,
            () -> executor,
            activeSock::get,
            () -> true,
            () -> "",
            () -> null,
            (frame, action) ->
            {
                if (frame == viewerFrame)
                {
                    snapshotLatch.countDown();
                }
            },
            frame ->
            {
                if (frame == viewerFrame)
                {
                    disposeLatch.countDown();
                }
            },
            0L);

        manager.onAwtEvent(new WindowEvent(viewerFrame, WindowEvent.WINDOW_OPENED));
        assertTrue(registeredLatch.await(2, TimeUnit.SECONDS));

        // Emit initial snapshot so watcher is established before Mux closes the session.
        stagePipe.write("{\"session_id\":88,\"selected\":true,\"mux_visible\":true,\"mux_frontmost\":true,"
            + "\"native_fullscreen\":false,\"x\":10,\"y\":10,\"width\":800,\"height\":600}\n");
        stagePipe.flush();
        assertTrue(snapshotLatch.await(2, TimeUnit.SECONDS));

        // Simulate Mux closing the viewer session while the bridge remains connected.
        stagePipe.close();
        assertTrue("expected viewer JFrame to be disposed when Mux closes its session",
            disposeLatch.await(2, TimeUnit.SECONDS));
    }

    @Test
    public void watchStageErrorReleasesTopWithoutDisposingViewerFrame() throws Exception
    {
        CountDownLatch registeredLatch = new CountDownLatch(1);
        CountDownLatch releaseTopLatch = new CountDownLatch(1);
        AtomicBoolean disposed = new AtomicBoolean(false);

        PipedWriter stagePipe = new PipedWriter();
        PipedReader stageReader = new PipedReader(stagePipe);

        OwOMuxClient client = new OwOMuxClient(
            (socketPath, reqLine, timeoutMs) ->
            {
                JsonObject req = new JsonParser().parse(reqLine).getAsJsonObject();
                String name = req.getAsJsonObject("params").get("name").getAsString();
                if ("register_external_app_session".equals(name))
                {
                    return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"session_id\":89}}");
                }
                if ("focus_session".equals(name))
                {
                    registeredLatch.countDown();
                }
                return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
            },
            (socketPath, sessionId, onSnapshot, onDisconnect) ->
                OwOMuxClient.createWatchStageForStream(
                    new BufferedReader(stageReader), stageReader, onSnapshot, onDisconnect));

        Path sock = Paths.get("/tmp/test-owo.sock");
        JFrame viewerFrame = mock(JFrame.class);
        when(viewerFrame.getTitle()).thenReturn("consts-Models: ErrorCase");
        when(viewerFrame.isDisplayable()).thenReturn(true);

        ViewerWindowDockManager manager = new ViewerWindowDockManager(
            client,
            () -> executor,
            () -> sock,
            () -> true,
            () -> "",
            () -> null,
            (frame, action) ->
            {
                if (frame == viewerFrame && action.getKind() == StageDockController.DockAction.Kind.RELEASE_TOP)
                {
                    releaseTopLatch.countDown();
                }
            },
            frame -> disposed.set(true),
            0L);

        manager.onAwtEvent(new WindowEvent(viewerFrame, WindowEvent.WINDOW_OPENED));
        assertTrue(registeredLatch.await(2, TimeUnit.SECONDS));

        // Simulate watch-stage JSON-RPC error instead of clean session close.
        stagePipe.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32000,\"message\":\"rejected\"}}\n");
        stagePipe.flush();
        stagePipe.close();

        assertTrue("expected RELEASE_TOP on watch-stage error", releaseTopLatch.await(2, TimeUnit.SECONDS));
        assertFalse("watch-stage error must not dispose viewer JFrame", disposed.get());
    }

    @Test
    public void bridgeDisconnectReleasesTopWithoutDisposingViewerFrame() throws Exception
    {
        CountDownLatch registeredLatch = new CountDownLatch(1);
        CountDownLatch releaseTopLatch = new CountDownLatch(1);
        AtomicBoolean disposed = new AtomicBoolean(false);

        PipedWriter stagePipe = new PipedWriter();
        PipedReader stageReader = new PipedReader(stagePipe);

        OwOMuxClient client = new OwOMuxClient(
            (socketPath, reqLine, timeoutMs) ->
            {
                JsonObject req = new JsonParser().parse(reqLine).getAsJsonObject();
                String name = req.getAsJsonObject("params").get("name").getAsString();
                if ("register_external_app_session".equals(name))
                {
                    return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"session_id\":91}}");
                }
                if ("focus_session".equals(name))
                {
                    registeredLatch.countDown();
                }
                return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
            },
            (socketPath, sessionId, onSnapshot, onDisconnect) ->
                OwOMuxClient.createWatchStageForStream(
                    new BufferedReader(stageReader), stageReader, onSnapshot, onDisconnect));

        AtomicReference<Path> activeSock = new AtomicReference<>(Paths.get("/tmp/test-owo.sock"));
        JFrame viewerFrame = mock(JFrame.class);
        when(viewerFrame.getTitle()).thenReturn("consts-Models: Tree");
        when(viewerFrame.isDisplayable()).thenReturn(true);

        ViewerWindowDockManager manager = new ViewerWindowDockManager(
            client,
            () -> executor,
            activeSock::get,
            () -> true,
            () -> "",
            () -> null,
            (frame, action) ->
            {
                if (frame == viewerFrame && action.getKind() == StageDockController.DockAction.Kind.RELEASE_TOP)
                {
                    releaseTopLatch.countDown();
                }
            },
            frame -> disposed.set(true),
            0L);

        manager.onAwtEvent(new WindowEvent(viewerFrame, WindowEvent.WINDOW_OPENED));
        assertTrue(registeredLatch.await(2, TimeUnit.SECONDS));

        // Simulate OwO Mux exiting (bridge disconnects at same time as viewer EOF).
        activeSock.set(null);
        stagePipe.close();

        assertTrue("expected RELEASE_TOP when bridge disconnects", releaseTopLatch.await(2, TimeUnit.SECONDS));
        assertFalse("bridge disconnect must not dispose viewer JFrame", disposed.get());
    }

    @Test
    public void windowOpenedWhenBridgeDisconnectedIsNoOp() throws Exception
    {
        AtomicBoolean rpcCalled = new AtomicBoolean(false);
        OwOMuxClient client = new OwOMuxClient(
            (socketPath, reqLine, timeoutMs) ->
            {
                rpcCalled.set(true);
                return Optional.empty();
            },
            (socketPath, sessionId, onSnapshot, onDisconnect) ->
            {
                throw new IOException("should not be called");
            });

        JFrame viewerFrame = mock(JFrame.class);
        when(viewerFrame.getTitle()).thenReturn("consts-Models: Goblin");
        when(viewerFrame.isDisplayable()).thenReturn(true);

        ViewerWindowDockManager manager = new ViewerWindowDockManager(
            client,
            () -> executor,
            () -> null,
            () -> true,
            () -> "",
            () -> null,
            (frame, action) -> {},
            frame -> {},
            0L);

        manager.onAwtEvent(new WindowEvent(viewerFrame, WindowEvent.WINDOW_OPENED));
        executor.submit(() -> {}).get(1, TimeUnit.SECONDS);
        assertFalse(rpcCalled.get());
    }
}
