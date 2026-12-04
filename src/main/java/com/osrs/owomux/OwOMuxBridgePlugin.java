package com.osrs.owomux;

import com.constsexp.ConstsExpPlugin;
import com.google.inject.Provides;
import java.awt.Canvas;
import java.awt.Frame;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.inject.Inject;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.input.MouseAdapter;
import net.runelite.client.input.MouseListener;
import net.runelite.client.input.MouseManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.plugins.PluginManager;
import net.runelite.client.ui.ContainableFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@PluginDescriptor(
    name = "OwO Mux Bridge",
    description = "Local bridge to OwO Mux for sidebar attention/logged-out states, chime handoff, and pixel-locked pane docking.",
    tags = {"owo", "mux", "bridge", "window", "dock", "alerts"}
)
public class OwOMuxBridgePlugin extends Plugin
{
    private static final Logger log = LoggerFactory.getLogger(OwOMuxBridgePlugin.class);
    private static final long RECONNECT_DELAY_SECONDS = 5L;

    @Inject
    private Client client;

    @Inject
    private OwOMuxBridgeConfig config;

    @Inject
    private PluginManager pluginManager;

    @Inject
    private MouseManager mouseManager;

    private final OwOMuxClient muxClient = new OwOMuxClient();
    private final OwOMuxStateMapper.Deduplicator deduplicator = new OwOMuxStateMapper.Deduplicator();

    private ScheduledExecutorService executor;
    private ScheduledFuture<?> reconnectFuture;
    private Thread shutdownHook;

    // Guarded by bridgeLock so connect, disconnect, watch-stage EOF, and JVM shutdown never race.
    private final Object bridgeLock = new Object();
    private volatile boolean started;
    private volatile Path activeBin;
    private volatile long activeSessionId = -1L;
    private OwOMuxClient.StageWatcher stageWatcher;
    private volatile StageDockController.StageSnapshot lastSnapshot;
    private volatile OwOMuxStateMapper.StatusUpdate lastMappedStatus;

    private final MouseListener interactionListener = new MouseAdapter()
    {
        @Override
        public MouseEvent mousePressed(MouseEvent mouseEvent)
        {
            if (isConnected())
            {
                scheduleStatusSync();
            }
            return mouseEvent;
        }
    };

    @Provides
    OwOMuxBridgeConfig provideConfig(ConfigManager configManager)
    {
        return configManager.getConfig(OwOMuxBridgeConfig.class);
    }

    @Override
    protected void startUp()
    {
        started = true;
        executor = Executors.newSingleThreadScheduledExecutor(r ->
        {
            Thread thread = new Thread(r, "owo-mux-bridge");
            thread.setDaemon(true);
            return thread;
        });
        mouseManager.registerMouseListener(interactionListener);
        shutdownHook = new Thread(this::cleanupOnJvmShutdown, "owo-mux-bridge-shutdown");
        try
        {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
        }
        catch (IllegalStateException ex)
        {
            log.debug("JVM already shutting down; skipping shutdown hook registration");
        }

        if (config.enableBridge())
        {
            executor.execute(this::connectIfNeeded);
        }
    }

    @Override
    protected void shutDown()
    {
        started = false;
        mouseManager.unregisterMouseListener(interactionListener);
        removeShutdownHook();
        disconnectAndReleaseSession();
        releaseWindowAlwaysOnTop();
        setConstsExpSoundMuted(false);

        ScheduledExecutorService exec = executor;
        executor = null;
        if (exec != null)
        {
            exec.shutdownNow();
        }
    }

    @Subscribe
    public void onGameStateChanged(GameStateChanged event)
    {
        if (isConnected())
        {
            scheduleStatusSync();
        }
    }

    @Subscribe
    public void onGameTick(GameTick event)
    {
        if (isConnected())
        {
            scheduleStatusSync();
        }
    }

    @Subscribe
    public void onConfigChanged(ConfigChanged event)
    {
        if (!OwOMuxBridgeConfig.GROUP.equals(event.getGroup()))
        {
            return;
        }

        ScheduledExecutorService exec = executor;
        if (exec == null || exec.isShutdown())
        {
            return;
        }

        String key = event.getKey();
        if (OwOMuxBridgeConfig.ENABLE_BRIDGE_KEY.equals(key))
        {
            if (config.enableBridge())
            {
                exec.execute(this::connectIfNeeded);
            }
            else
            {
                exec.execute(() ->
                {
                    disconnectAndReleaseSession();
                    releaseWindowAlwaysOnTop();
                });
            }
        }
        else if (OwOMuxBridgeConfig.MUTE_CHIMES_KEY.equals(key))
        {
            syncChimeMute();
        }
        else if (OwOMuxBridgeConfig.DOCK_TO_PANE_KEY.equals(key))
        {
            if (!config.dockToTerminalPane())
            {
                releaseWindowAlwaysOnTop();
            }
            else
            {
                StageDockController.StageSnapshot snapshot = lastSnapshot;
                if (snapshot != null && isConnected())
                {
                    applyDockAction(StageDockController.decide(snapshot, true));
                }
            }
        }
        else if (OwOMuxBridgeConfig.SESSION_TITLE_KEY.equals(key)
            || OwOMuxBridgeConfig.SESSION_FOLDER_KEY.equals(key)
            || OwOMuxBridgeConfig.OWO_MUX_BIN_KEY.equals(key))
        {
            exec.execute(() ->
            {
                disconnectAndReleaseSession();
                if (config.enableBridge())
                {
                    connectIfNeeded();
                }
            });
        }
    }

    private boolean isConnected()
    {
        return activeSessionId > 0L && activeBin != null;
    }

    private void connectIfNeeded()
    {
        if (!started || !config.enableBridge() || isConnected())
        {
            return;
        }

        Optional<Path> binOpt = muxClient.resolveBinary(config.owoMuxBin());
        if (!binOpt.isPresent())
        {
            log.debug("owo-mux binary not found; retrying in {}s", RECONNECT_DELAY_SECONDS);
            scheduleReconnect();
            return;
        }

        Path bin = binOpt.get();
        long pid = ProcessHandle.current().pid();
        Long adoptSessionId = OwOMuxClient.parseAdoptSessionId(System.getenv(OwOMuxClient.ADOPT_SESSION_ENV));
        OptionalLong sessionIdOpt = muxClient.registerApp(
            bin, config.sessionTitle(), config.sessionFolder(), pid, adoptSessionId);
        if (!sessionIdOpt.isPresent())
        {
            log.debug("OwO Mux not reachable; retrying in {}s", RECONNECT_DELAY_SECONDS);
            scheduleReconnect();
            return;
        }

        long sessionId = sessionIdOpt.getAsLong();
        OwOMuxClient.StageWatcher watcher;
        try
        {
            watcher = muxClient.createWatchStage(bin, sessionId,
                snapshot -> onStageSnapshot(sessionId, snapshot),
                () -> onWatchStageDisconnected(sessionId));
        }
        catch (IOException ex)
        {
            log.debug("Failed to start owo-mux watch-stage: {}", ex.getMessage());
            muxClient.releaseApp(bin, sessionId);
            scheduleReconnect();
            return;
        }

        synchronized (bridgeLock)
        {
            if (!started || !config.enableBridge())
            {
                watcher.close();
                muxClient.releaseApp(bin, sessionId);
                return;
            }
            cancelReconnectLocked();
            activeBin = bin;
            activeSessionId = sessionId;
            stageWatcher = watcher;
            deduplicator.reset();
        }

        // Start reading only after session state is published so immediate snapshots or EOF are never missed.
        watcher.start();
        syncChimeMute();
        syncStatusNow();
        log.info("Connected to OwO Mux as session {}", sessionId);
    }

    private void onStageSnapshot(long expectedSessionId, StageDockController.StageSnapshot snapshot)
    {
        if (!started || activeSessionId != expectedSessionId)
        {
            return;
        }
        lastSnapshot = snapshot;
        applyDockAction(StageDockController.decide(snapshot, config.dockToTerminalPane()));
    }

    private void onWatchStageDisconnected(long disconnectedSessionId)
    {
        ScheduledExecutorService exec = executor;
        if (exec == null || exec.isShutdown())
        {
            return;
        }
        exec.execute(() -> handleDisconnect(disconnectedSessionId));
    }

    private void handleDisconnect(long expectedSessionId)
    {
        boolean disconnected;
        synchronized (bridgeLock)
        {
            if (activeSessionId != expectedSessionId)
            {
                return;
            }
            disconnected = true;
            closeWatcherLocked();
            activeSessionId = -1L;
            activeBin = null;
            lastSnapshot = null;
            deduplicator.reset();
        }

        if (disconnected)
        {
            setConstsExpSoundMuted(false);
            releaseWindowAlwaysOnTop();
            if (started && config.enableBridge())
            {
                scheduleReconnect();
            }
        }
    }

    private void disconnectAndReleaseSession()
    {
        Path binToRelease;
        long sessionIdToRelease;
        synchronized (bridgeLock)
        {
            cancelReconnectLocked();
            closeWatcherLocked();
            binToRelease = activeBin;
            sessionIdToRelease = activeSessionId;
            activeBin = null;
            activeSessionId = -1L;
            lastSnapshot = null;
            deduplicator.reset();
        }

        setConstsExpSoundMuted(false);
        if (binToRelease != null && sessionIdToRelease > 0L)
        {
            muxClient.releaseApp(binToRelease, sessionIdToRelease);
        }
    }

    private void cleanupOnJvmShutdown()
    {
        started = false;
        disconnectAndReleaseSession();
    }

    private void closeWatcherLocked()
    {
        if (stageWatcher != null)
        {
            stageWatcher.close();
            stageWatcher = null;
        }
    }

    private void scheduleReconnect()
    {
        ScheduledExecutorService exec = executor;
        if (!started || !config.enableBridge() || exec == null || exec.isShutdown())
        {
            return;
        }
        synchronized (bridgeLock)
        {
            if (isConnected())
            {
                return;
            }
            if (reconnectFuture != null && !reconnectFuture.isDone())
            {
                return;
            }
            reconnectFuture = exec.schedule(this::connectIfNeeded, RECONNECT_DELAY_SECONDS, TimeUnit.SECONDS);
        }
    }

    private void cancelReconnectLocked()
    {
        if (reconnectFuture != null)
        {
            reconnectFuture.cancel(false);
            reconnectFuture = null;
        }
    }

    private void scheduleStatusSync()
    {
        ScheduledExecutorService exec = executor;
        if (exec != null && !exec.isShutdown())
        {
            exec.execute(this::syncStatusNow);
        }
    }

    private void syncStatusNow()
    {
        Path bin = activeBin;
        long sessionId = activeSessionId;
        if (!started || bin == null || sessionId <= 0L)
        {
            return;
        }

        syncChimeMute();

        GameState gameState = client.getGameState();
        ConstsExpPlugin constsExp = findConstsExpPlugin();
        String activeAlert = constsExp != null ? constsExp.getActiveAlertLabel() : null;
        OwOMuxStateMapper.StatusUpdate next = OwOMuxStateMapper.map(gameState, activeAlert, lastMappedStatus);
        lastMappedStatus = next;

        if (!deduplicator.shouldEmit(next))
        {
            return;
        }

        boolean ok = muxClient.setStatus(bin, sessionId, next.getStatus(), next.getSubtitle());
        if (!ok)
        {
            handleDisconnect(sessionId);
        }
    }

    private void syncChimeMute()
    {
        setConstsExpSoundMuted(isConnected() && config.muteChimesWhenConnected());
    }

    private void setConstsExpSoundMuted(boolean muted)
    {
        ConstsExpPlugin constsExp = findConstsExpPlugin();
        if (constsExp != null)
        {
            constsExp.setExternalSoundMuted(muted);
        }
    }

    private ConstsExpPlugin findConstsExpPlugin()
    {
        if (pluginManager == null)
        {
            return null;
        }
        for (Plugin plugin : pluginManager.getPlugins())
        {
            if (plugin instanceof ConstsExpPlugin && pluginManager.isPluginEnabled(plugin))
            {
                return (ConstsExpPlugin) plugin;
            }
        }
        return null;
    }

    private void applyDockAction(StageDockController.DockAction action)
    {
        if (action == null || action.getKind() == StageDockController.DockAction.Kind.NONE)
        {
            return;
        }
        SwingUtilities.invokeLater(() ->
        {
            JFrame frame = resolveRuneLiteFrame();
            if (frame == null)
            {
                return;
            }
            switch (action.getKind())
            {
                case DOCK_FRONT:
                    Rectangle target = action.getBounds();
                    if ((frame.getExtendedState() & Frame.ICONIFIED) != 0)
                    {
                        frame.setExtendedState(frame.getExtendedState() & ~Frame.ICONIFIED);
                    }
                    if (target != null && !target.equals(frame.getBounds()))
                    {
                        frame.setBounds(target);
                    }
                    if (!frame.isAlwaysOnTop())
                    {
                        frame.setAlwaysOnTop(true);
                    }
                    frame.toFront();
                    break;
                case PARK_BACK:
                    if (frame.isAlwaysOnTop())
                    {
                        frame.setAlwaysOnTop(false);
                    }
                    // Never call setVisible(false): OSRS keeps rendering with 0ms instant switch.
                    frame.toBack();
                    break;
                case RELEASE_TOP:
                    if (frame.isAlwaysOnTop())
                    {
                        frame.setAlwaysOnTop(false);
                    }
                    break;
                default:
                    break;
            }
        });
    }

    private void releaseWindowAlwaysOnTop()
    {
        applyDockAction(StageDockController.DockAction.releaseTop());
    }

    private JFrame resolveRuneLiteFrame()
    {
        Canvas canvas = client != null ? client.getCanvas() : null;
        if (canvas != null)
        {
            Window ancestor = SwingUtilities.getWindowAncestor(canvas);
            if (ancestor instanceof JFrame)
            {
                return (JFrame) ancestor;
            }
        }
        for (Frame frame : Frame.getFrames())
        {
            if (frame instanceof ContainableFrame && frame.isDisplayable())
            {
                return (ContainableFrame) frame;
            }
        }
        return null;
    }

    private void removeShutdownHook()
    {
        Thread hook = shutdownHook;
        shutdownHook = null;
        if (hook != null)
        {
            try
            {
                Runtime.getRuntime().removeShutdownHook(hook);
            }
            catch (IllegalStateException ignored)
            {
                // Already in JVM shutdown sequence.
            }
        }
    }
}
