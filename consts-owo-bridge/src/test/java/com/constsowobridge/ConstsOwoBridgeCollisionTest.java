package com.constsowobridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.constsexp.ConstsExpPlugin;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.owo.osrs.OwoOsrsBridgePlugin;
import java.awt.Rectangle;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.JFrame;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.events.PluginChanged;
import net.runelite.client.input.MouseManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginManager;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.components.colorpicker.ColorPickerManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ConstsOwoBridgeCollisionTest
{
    private Path tempDir;
    private Path fakeSocket;
    private ConstsOwoBridgePlugin plugin;
    private Client client;
    private ConstsOwoBridgeConfig config;
    private ConfigManager configManager;
    private PluginManager pluginManager;
    private ConstsExpPlugin constsExp;
    private OwoOsrsBridgePlugin owoOsrsBridge;
    private JFrame mainFrame;
    private AtomicBoolean frameAlwaysOnTop;
    private AtomicReference<Rectangle> frameBounds;
    private List<String> rpcMethods;
    private AtomicReference<PipedWriter> stagePipeRef;
    private AtomicReference<CountDownLatch> watchStartedLatchRef;
    private AtomicReference<CountDownLatch> releaseLatchRef;
    private AtomicInteger sessionCounter;

    @Before
    public void setUp() throws Exception
    {
        tempDir = Files.createTempDirectory("consts-owo-bridge-collision-test");
        fakeSocket = tempDir.resolve("control.sock");
        Files.writeString(fakeSocket, "");

        client = mock(Client.class);
        when(client.getGameState()).thenReturn(GameState.LOGGED_IN);

        config = mock(ConstsOwoBridgeConfig.class);
        when(config.enableBridge()).thenReturn(true);
        when(config.muteChimesWhenConnected()).thenReturn(true);
        when(config.dockToTerminalPane()).thenReturn(true);
        when(config.sessionTitle()).thenReturn("OSRS");
        when(config.sessionFolder()).thenReturn("");
        when(config.owoMuxBin()).thenReturn(fakeSocket.toString());

        configManager = mock(ConfigManager.class);
        when(configManager.getConfigDescriptor(any())).thenCallRealMethod();
        when(configManager.getConfiguration(anyString(), anyString())).thenReturn("true");

        pluginManager = mock(PluginManager.class);
        constsExp = spy(new ConstsExpPlugin());
        owoOsrsBridge = new OwoOsrsBridgePlugin();

        frameAlwaysOnTop = new AtomicBoolean(false);
        frameBounds = new AtomicReference<>(new Rectangle(0, 0, 800, 600));
        mainFrame = mock(JFrame.class);
        when(mainFrame.isDisplayable()).thenReturn(true);
        when(mainFrame.getExtendedState()).thenReturn(0);
        when(mainFrame.getBounds()).thenAnswer(inv -> new Rectangle(frameBounds.get()));
        when(mainFrame.isAlwaysOnTop()).thenAnswer(inv -> frameAlwaysOnTop.get());
        doAnswer(inv ->
        {
            frameBounds.set(new Rectangle((Rectangle) inv.getArgument(0)));
            return null;
        }).when(mainFrame).setBounds(any(Rectangle.class));
        doAnswer(inv ->
        {
            frameAlwaysOnTop.set((Boolean) inv.getArgument(0));
            return null;
        }).when(mainFrame).setAlwaysOnTop(anyBoolean());

        rpcMethods = Collections.synchronizedList(new ArrayList<>());
        stagePipeRef = new AtomicReference<>();
        watchStartedLatchRef = new AtomicReference<>(new CountDownLatch(1));
        releaseLatchRef = new AtomicReference<>(new CountDownLatch(1));
        sessionCounter = new AtomicInteger(40);

        OwOMuxClient muxClient = new OwOMuxClient(
            (socketPath, reqLine, timeoutMs) ->
            {
                JsonObject req = new JsonParser().parse(reqLine).getAsJsonObject();
                String name = req.getAsJsonObject("params").get("name").getAsString();
                rpcMethods.add(name);
                if ("register_external_app_session".equals(name))
                {
                    int sid = sessionCounter.incrementAndGet();
                    return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"session_id\":" + sid + "}}");
                }
                if ("release_external_app_session".equals(name))
                {
                    releaseLatchRef.get().countDown();
                }
                return Optional.of("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
            },
            (socketPath, sessionId, onSnapshot, onDisconnect) ->
            {
                PipedWriter pipe = new PipedWriter();
                PipedReader reader = new PipedReader(pipe);
                stagePipeRef.set(pipe);
                watchStartedLatchRef.get().countDown();
                return OwOMuxClient.createWatchStageForStream(
                    new BufferedReader(reader), reader, onSnapshot, onDisconnect);
            });

        plugin = new ConstsOwoBridgePlugin(
            muxClient,
            () -> mainFrame,
            (supplier, action) -> ConstsOwoBridgePlugin.applyDockActionOnEdt(supplier.get(), action));

        setField(plugin, "client", client);
        setField(plugin, "config", config);
        setField(plugin, "configManager", configManager);
        setField(plugin, "clientToolbar", mock(ClientToolbar.class));
        setField(plugin, "colorPickerManager", mock(ColorPickerManager.class));
        setField(plugin, "eventBus", mock(EventBus.class));
        setField(plugin, "pluginManager", pluginManager);
        setField(plugin, "mouseManager", mock(MouseManager.class));
    }

    @After
    public void tearDown() throws Exception
    {
        if (plugin != null)
        {
            plugin.shutDown();
        }
        closePipe();
        Files.deleteIfExists(fakeSocket);
        Files.deleteIfExists(tempDir);
    }

    @Test
    public void yieldsDockingAndChimeMuteWhenOwoOsrsBridgeIsEnabledAtStartup() throws Exception
    {
        configurePlugins(Arrays.asList(constsExp, owoOsrsBridge), true, true, true);

        // Simulate owo-osrs-bridge already owning ConstsExp mute and JFrame alwaysOnTop/bounds.
        constsExp.setExternalSoundMuted(true);
        frameAlwaysOnTop.set(true);
        frameBounds.set(new Rectangle(50, 60, 1000, 700));
        org.mockito.Mockito.clearInvocations(constsExp, mainFrame);

        plugin.startUp();
        flushExecutor(plugin);

        // Emit config toggles, a stray mux.stage bounds update, and plugin shutdown/reload.
        plugin.onConfigChanged(configChanged(ConstsOwoBridgeConfig.MUTE_CHIMES_KEY));
        plugin.onConfigChanged(configChanged(ConstsOwoBridgeConfig.DOCK_TO_PANE_KEY));
        plugin.onStageSnapshot(41L, new StageDockController.StageSnapshot(
            41L, true, true, true, false, 300, 200, 1280, 720));
        flushExecutor(plugin);

        plugin.shutDown();
        plugin = null;

        assertTrue("consts-owo-bridge must not connect to OwO Mux while yielded", rpcMethods.isEmpty());
        verify(mainFrame, never()).setBounds(any(Rectangle.class));
        verify(mainFrame, never()).setAlwaysOnTop(anyBoolean());
        verify(mainFrame, never()).toFront();
        verify(mainFrame, never()).toBack();
        verify(constsExp, never()).setExternalSoundMuted(anyBoolean());
        assertTrue("owo-osrs-bridge chime mute must remain intact", constsExp.isExternalSoundMuted());
        assertTrue("owo-osrs-bridge alwaysOnTop must remain intact", frameAlwaysOnTop.get());
        assertEquals(new Rectangle(50, 60, 1000, 700), frameBounds.get());
    }

    @Test
    public void yieldsDuringStartupEvenBeforeOwoOsrsBridgeIsMarkedActive() throws Exception
    {
        // RuneLite startup order: OwoOsrsBridgePlugin is enabled in config before its startUp() runs.
        configurePlugins(Arrays.asList(constsExp, owoOsrsBridge), true, true, false);
        constsExp.setExternalSoundMuted(true);
        org.mockito.Mockito.clearInvocations(constsExp, mainFrame);

        plugin.startUp();
        flushExecutor(plugin);
        plugin.shutDown();
        plugin = null;

        assertTrue("must yield when OwoOsrsBridgePlugin is enabled even before active", rpcMethods.isEmpty());
        verify(mainFrame, never()).setBounds(any(Rectangle.class));
        verify(mainFrame, never()).setAlwaysOnTop(anyBoolean());
        verify(constsExp, never()).setExternalSoundMuted(anyBoolean());
        assertTrue(constsExp.isExternalSoundMuted());
    }

    @Test
    public void normalSinglePluginFlowDocksMutesAndRestoresWhenOwoOsrsBridgeIsAbsentOrDisabled() throws Exception
    {
        // OwoOsrsBridgePlugin is loaded in PluginManager, but disabled and inactive.
        configurePlugins(Arrays.asList(constsExp, owoOsrsBridge), true, false, false);

        plugin.startUp();
        assertTrue("expected watch_stage to start", watchStartedLatchRef.get().await(2, TimeUnit.SECONDS));
        flushExecutor(plugin);

        assertTrue("consts-owo-bridge should mute ConstsExp when connected alone", constsExp.isExternalSoundMuted());

        // Emit mux.stage bounds update.
        stagePipeRef.get().write(
            "{\"session_id\":41,\"selected\":true,\"mux_visible\":true,\"mux_frontmost\":true,"
                + "\"native_fullscreen\":false,\"x\":240,\"y\":48,\"width\":1200,\"height\":820}\n");
        stagePipeRef.get().flush();

        assertTrue("expected JFrame bounds update", waitUntil(() ->
            new Rectangle(240, 48, 1200, 820).equals(frameBounds.get()) && frameAlwaysOnTop.get()));

        // Emit disconnect via stage EOF.
        closePipe();
        assertTrue("expected chimes and alwaysOnTop restored on disconnect", waitUntil(() ->
            !constsExp.isExternalSoundMuted() && !frameAlwaysOnTop.get()));
    }

    @Test
    public void shutdownAndDisconnectDoNotClobberExternallyOwnedConstsExpMute() throws Exception
    {
        configurePlugins(Collections.singletonList(constsExp), true, false, false);
        constsExp.setExternalSoundMuted(true);
        org.mockito.Mockito.clearInvocations(constsExp);

        plugin.startUp();
        assertTrue(watchStartedLatchRef.get().await(2, TimeUnit.SECONDS));
        flushExecutor(plugin);

        plugin.shutDown();
        plugin = null;

        verify(constsExp, never()).setExternalSoundMuted(false);
        assertTrue("externally owned mute must not be cleared on shutdown", constsExp.isExternalSoundMuted());
    }

    @Test
    public void restoresOwnedMuteEvenIfConstsExpWasDisabledBeforeDisconnect() throws Exception
    {
        configurePlugins(Collections.singletonList(constsExp), true, false, false);

        plugin.startUp();
        assertTrue(watchStartedLatchRef.get().await(2, TimeUnit.SECONDS));
        flushExecutor(plugin);
        assertTrue(constsExp.isExternalSoundMuted());

        // Simulate ConstsExp disabled before bridge shuts down.
        when(pluginManager.isPluginEnabled(constsExp)).thenReturn(false);

        plugin.shutDown();
        plugin = null;

        assertFalse("owned mute must restore cleanly even if ConstsExp was temporarily disabled",
            constsExp.isExternalSoundMuted());
    }

    @Test
    public void yieldsMidSessionWhenOwoOsrsBridgeStartsWithoutClobberingFrameOrMute() throws Exception
    {
        configurePlugins(Collections.singletonList(constsExp), true, false, false);

        plugin.startUp();
        assertTrue(watchStartedLatchRef.get().await(2, TimeUnit.SECONDS));
        flushExecutor(plugin);

        // First dock and mute normally while running alone.
        stagePipeRef.get().write(
            "{\"session_id\":41,\"selected\":true,\"mux_visible\":true,\"mux_frontmost\":true,"
                + "\"native_fullscreen\":false,\"x\":100,\"y\":80,\"width\":1024,\"height\":768}\n");
        stagePipeRef.get().flush();
        assertTrue(waitUntil(() ->
            new Rectangle(100, 80, 1024, 768).equals(frameBounds.get()) && frameAlwaysOnTop.get()));
        assertTrue(constsExp.isExternalSoundMuted());

        // Now owo-osrs-bridge activates mid-session.
        configurePlugins(Arrays.asList(constsExp, owoOsrsBridge), true, true, true);
        org.mockito.Mockito.clearInvocations(constsExp, mainFrame);

        plugin.onPluginChanged(new PluginChanged(owoOsrsBridge, true));
        assertTrue("expected release_external_app_session when yielding mid-session",
            releaseLatchRef.get().await(2, TimeUnit.SECONDS));
        flushExecutor(plugin);

        // Stray mux.stage update + EOF disconnect + shutdown must not touch JFrame or ConstsExp mute.
        plugin.onStageSnapshot(41L, new StageDockController.StageSnapshot(
            41L, true, true, true, false, 10, 10, 640, 480));
        closePipe();
        flushExecutor(plugin);
        plugin.shutDown();
        plugin = null;

        verify(mainFrame, never()).setBounds(any(Rectangle.class));
        verify(mainFrame, never()).setAlwaysOnTop(anyBoolean());
        verify(mainFrame, never()).toFront();
        verify(mainFrame, never()).toBack();
        verify(constsExp, never()).setExternalSoundMuted(anyBoolean());
        assertTrue("mute must stay true for owo-osrs-bridge", constsExp.isExternalSoundMuted());
        assertTrue("alwaysOnTop must stay untouched for owo-osrs-bridge", frameAlwaysOnTop.get());
    }

    @Test
    public void staysYieldedDuringOwoOsrsBridgeReloadAndResumesOnlyWhenDisabled() throws Exception
    {
        configurePlugins(Arrays.asList(constsExp, owoOsrsBridge), true, true, true);

        plugin.startUp();
        flushExecutor(plugin);
        assertTrue(rpcMethods.isEmpty());

        // Reload: OwoOsrsBridgePlugin stops temporarily while still enabled in RuneLite config.
        when(pluginManager.isPluginActive(owoOsrsBridge)).thenReturn(false);
        plugin.onPluginChanged(new PluginChanged(owoOsrsBridge, false));
        flushExecutor(plugin);
        assertTrue("must stay yielded while OwoOsrsBridgePlugin remains enabled during reload",
            rpcMethods.isEmpty());

        // Full disable: both enabled and active become false -> consts-owo-bridge resumes cleanly.
        when(pluginManager.isPluginEnabled(owoOsrsBridge)).thenReturn(false);
        plugin.onPluginChanged(new PluginChanged(owoOsrsBridge, false));
        assertTrue("expected consts-owo-bridge to resume and connect after owo-osrs-bridge disables",
            watchStartedLatchRef.get().await(2, TimeUnit.SECONDS));
        flushExecutor(plugin);

        assertTrue(constsExp.isExternalSoundMuted());
        stagePipeRef.get().write(
            "{\"session_id\":41,\"selected\":true,\"mux_visible\":true,\"mux_frontmost\":true,"
                + "\"native_fullscreen\":false,\"x\":120,\"y\":40,\"width\":1100,\"height\":800}\n");
        stagePipeRef.get().flush();
        assertTrue(waitUntil(() ->
            new Rectangle(120, 40, 1100, 800).equals(frameBounds.get()) && frameAlwaysOnTop.get()));

        plugin.shutDown();
        plugin = null;

        assertFalse("resumed bridge must restore chimes on shutdown", constsExp.isExternalSoundMuted());
        assertFalse("resumed bridge must release alwaysOnTop on shutdown", frameAlwaysOnTop.get());
    }

    @Test
    public void directStageSnapshotWhileOwoOsrsBridgeIsActivePerformsZeroFrameWrites() throws Exception
    {
        configurePlugins(Collections.singletonList(constsExp), true, false, false);
        plugin.startUp();
        assertTrue(watchStartedLatchRef.get().await(2, TimeUnit.SECONDS));
        flushExecutor(plugin);

        // Simulate OwoOsrsBridgePlugin becoming active before PluginChanged is delivered.
        configurePlugins(Arrays.asList(constsExp, owoOsrsBridge), true, true, true);
        org.mockito.Mockito.clearInvocations(constsExp, mainFrame);

        plugin.onStageSnapshot(41L, new StageDockController.StageSnapshot(
            41L, true, true, true, false, 300, 100, 1200, 800));
        flushExecutor(plugin);

        verify(mainFrame, never()).setBounds(any(Rectangle.class));
        verify(mainFrame, never()).setAlwaysOnTop(anyBoolean());
        verify(constsExp, never()).setExternalSoundMuted(anyBoolean());
    }

    private void configurePlugins(List<Plugin> plugins, boolean constsExpEnabled,
        boolean owoBridgeEnabled, boolean owoBridgeActive)
    {
        when(pluginManager.getPlugins()).thenReturn(plugins);
        when(pluginManager.isPluginEnabled(constsExp)).thenReturn(constsExpEnabled);
        when(pluginManager.isPluginEnabled(owoOsrsBridge)).thenReturn(owoBridgeEnabled);
        when(pluginManager.isPluginActive(owoOsrsBridge)).thenReturn(owoBridgeActive);
    }

    private static ConfigChanged configChanged(String key)
    {
        ConfigChanged event = new ConfigChanged();
        event.setGroup(ConstsOwoBridgeConfig.GROUP);
        event.setKey(key);
        return event;
    }

    private void closePipe()
    {
        PipedWriter pipe = stagePipeRef.getAndSet(null);
        if (pipe != null)
        {
            try
            {
                pipe.close();
            }
            catch (IOException ignored)
            {
            }
        }
    }

    private static void flushExecutor(ConstsOwoBridgePlugin target) throws Exception
    {
        Field f = ConstsOwoBridgePlugin.class.getDeclaredField("executor");
        f.setAccessible(true);
        ScheduledExecutorService exec = (ScheduledExecutorService) f.get(target);
        if (exec != null && !exec.isShutdown())
        {
            exec.submit(() -> {}).get(2, TimeUnit.SECONDS);
        }
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException
    {
        long deadline = System.currentTimeMillis() + 2_000L;
        while (System.currentTimeMillis() < deadline)
        {
            if (condition.getAsBoolean())
            {
                return true;
            }
            Thread.sleep(10L);
        }
        return condition.getAsBoolean();
    }

    private static void setField(Object target, String name, Object value) throws Exception
    {
        Field f = ConstsOwoBridgePlugin.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
