package com.constsowobridge;

import com.constsexp.ConstsExpPlugin;
import com.google.inject.Provides;
import java.awt.AWTEvent;
import java.awt.BorderLayout;
import java.awt.Canvas;
import java.awt.Frame;
import java.awt.HeadlessException;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.AWTEventListener;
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
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.input.MouseAdapter;
import net.runelite.client.input.MouseListener;
import net.runelite.client.input.MouseManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.plugins.PluginManager;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.ContainableFrame;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.NavigationButton;
import net.runelite.client.ui.components.colorpicker.ColorPickerManager;
import net.runelite.client.util.ImageUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@PluginDescriptor(
    name = ConstsOwoBridgePlugin.NAME,
    description = ConstsOwoBridgePlugin.DESCRIPTION,
    tags = {"owo", "mux", "bridge", "window", "dock", "alerts"}
)
public class ConstsOwoBridgePlugin extends Plugin
{
    static final String NAME = "consts-OwO-Bridge";
    static final String DESCRIPTION = "Connects RuneLite to a local OwO Mux instance for sidebar status, chime handoff, and pixel-locked pane docking";
    static final String ABOUT_TITLE = "About OwO Mux";
    static final String ABOUT_BODY = "OwO Mux is a native macOS desktop cockpit for running parallel AI coding agents and terminal sessions in one window. With this bridge enabled, RuneLite appears as a sidebar session in OwO Mux, surfaces consts-EXP alerts and logged-out status, hands off alert chimes while connected, and docks cleanly into the center stage pane.";

    private static final Logger log = LoggerFactory.getLogger(ConstsOwoBridgePlugin.class);
    static final long RECONNECT_BASE_DELAY_SECONDS = 5L;
    static final long RECONNECT_MAX_DELAY_SECONDS = 30L;

    @Inject
    private Client client;

    @Inject
    private ConstsOwoBridgeConfig config;

    @Inject
    private ConfigManager configManager;

    @Inject
    private ClientToolbar clientToolbar;

    @Inject
    private ColorPickerManager colorPickerManager;

    @Inject
    private EventBus eventBus;

    @Inject
    private PluginManager pluginManager;

    @Inject
    private MouseManager mouseManager;

    private ConfigSidePanel configPanel;
    private NavigationButton navButton;

    private final OwOMuxClient muxClient = new OwOMuxClient();
    private final OwOMuxStateMapper.Deduplicator deduplicator = new OwOMuxStateMapper.Deduplicator();

    private volatile ScheduledExecutorService executor;
    private ScheduledFuture<?> reconnectFuture;
    private Thread shutdownHook;

    // Guarded by bridgeLock so connect, disconnect, watch-stage EOF, and JVM shutdown never race.
    private final Object bridgeLock = new Object();
    private volatile boolean started;
    private volatile Path activeSocket;
    private volatile long activeSessionId = -1L;
    private volatile long lastLoggedSessionId = -1L;
    private int consecutiveDisconnects;
    private OwOMuxClient.StageWatcher stageWatcher;
    private volatile StageDockController.StageSnapshot lastSnapshot;
    private volatile OwOMuxStateMapper.StatusUpdate lastMappedStatus;
    private volatile ViewerWindowDockManager viewerDockManager;
    private AWTEventListener viewerWindowListener;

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
    ConstsOwoBridgeConfig provideConfig(ConfigManager configManager)
    {
        return configManager.getConfig(ConstsOwoBridgeConfig.class);
    }

    @Override
    protected void startUp()
    {
        started = true;
        configPanel = sidePanel(configManager, colorPickerManager, config, this);
        eventBus.register(configPanel);
        navButton = NavigationButton.builder()
            .tooltip(NAME)
            .icon(ImageUtil.loadImageResource(getClass(), "panel_icon.png"))
            .priority(9)
            .panel(configPanel)
            .build();
        clientToolbar.addNavigation(navButton);

        executor = Executors.newSingleThreadScheduledExecutor(r ->
        {
            Thread thread = new Thread(r, "consts-owo-bridge");
            thread.setDaemon(true);
            return thread;
        });
        viewerDockManager = new ViewerWindowDockManager(
            muxClient,
            () -> executor,
            () -> activeSocket,
            () -> config.dockToTerminalPane(),
            () -> config.sessionFolder(),
            this::resolveRuneLiteFrame,
            ConstsOwoBridgePlugin::applyDockActionToFrame,
            frame -> SwingUtilities.invokeLater(frame::dispose),
            ViewerWindowDockManager.DEFAULT_DISPOSE_GRACE_MS);
        registerViewerWindowListener();
        mouseManager.registerMouseListener(interactionListener);
        shutdownHook = new Thread(this::cleanupOnJvmShutdown, "consts-owo-bridge-shutdown");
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

    /** The sidebar panel: title + master switch over the settings, with a short description of OwO Mux underneath. */
    static ConfigSidePanel sidePanel(ConfigManager configManager, ColorPickerManager colorPickerManager,
        ConstsOwoBridgeConfig config, Plugin plugin)
    {
        ConfigSidePanel panel = new ConfigSidePanel(configManager, colorPickerManager, config, plugin, NAME,
            DESCRIPTION, ConstsOwoBridgeConfig.ENABLE_BRIDGE_KEY);
        panel.add(aboutOwOMuxPanel(), BorderLayout.SOUTH);
        return panel;
    }

    static JPanel aboutOwOMuxPanel()
    {
        JPanel card = new JPanel(new BorderLayout(0, 6));
        card.setBackground(ColorScheme.DARKER_GRAY_COLOR);
        card.setBorder(new CompoundBorder(
            new MatteBorder(1, 0, 0, 0, ColorScheme.MEDIUM_GRAY_COLOR),
            new EmptyBorder(10, 10, 12, 10)));

        JLabel heading = new JLabel(ABOUT_TITLE);
        heading.setForeground(ColorScheme.BRAND_ORANGE);
        heading.setFont(FontManager.getRunescapeBoldFont());
        card.add(heading, BorderLayout.NORTH);

        JLabel body = new JLabel("<html><body style='width: 175px'>" + ABOUT_BODY + "</body></html>");
        body.setForeground(ColorScheme.LIGHT_GRAY_COLOR);
        body.setFont(FontManager.getRunescapeSmallFont());
        card.add(body, BorderLayout.CENTER);

        return card;
    }

    static long nextReconnectDelaySeconds(int consecutiveDisconnects)
    {
        if (consecutiveDisconnects <= 0)
        {
            return RECONNECT_BASE_DELAY_SECONDS;
        }
        int shift = Math.min(consecutiveDisconnects, 4);
        return Math.min(RECONNECT_MAX_DELAY_SECONDS, RECONNECT_BASE_DELAY_SECONDS << shift);
    }

    @Override
    protected void shutDown()
    {
        started = false;
        if (navButton != null)
        {
            clientToolbar.removeNavigation(navButton);
            navButton = null;
        }
        if (configPanel != null)
        {
            eventBus.unregister(configPanel);
            configPanel = null;
        }
        mouseManager.unregisterMouseListener(interactionListener);
        unregisterViewerWindowListener();
        removeShutdownHook();
        disconnectAndReleaseSession();
        releaseWindowAlwaysOnTop();
        setConstsExpSoundMuted(false);
        viewerDockManager = null;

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
        if (!ConstsOwoBridgeConfig.GROUP.equals(event.getGroup()))
        {
            return;
        }

        ScheduledExecutorService exec = executor;
        if (exec == null || exec.isShutdown())
        {
            return;
        }

        String key = event.getKey();
        if (ConstsOwoBridgeConfig.ENABLE_BRIDGE_KEY.equals(key))
        {
            if (config.enableBridge())
            {
                resetReconnectBackoff();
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
        else if (ConstsOwoBridgeConfig.MUTE_CHIMES_KEY.equals(key))
        {
            syncChimeMute();
        }
        else if (ConstsOwoBridgeConfig.DOCK_TO_PANE_KEY.equals(key))
        {
            boolean dockEnabled = config.dockToTerminalPane();
            if (!dockEnabled)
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
            ViewerWindowDockManager manager = viewerDockManager;
            if (manager != null)
            {
                manager.onDockPreferenceChanged(dockEnabled);
            }
        }
        else if (ConstsOwoBridgeConfig.SESSION_TITLE_KEY.equals(key)
            || ConstsOwoBridgeConfig.SESSION_FOLDER_KEY.equals(key)
            || ConstsOwoBridgeConfig.OWO_MUX_BIN_KEY.equals(key))
        {
            resetReconnectBackoff();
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
        return activeSessionId > 0L && activeSocket != null;
    }

    private void resetReconnectBackoff()
    {
        synchronized (bridgeLock)
        {
            consecutiveDisconnects = 0;
        }
    }

    private void connectIfNeeded()
    {
        if (!started || !config.enableBridge() || isConnected())
        {
            return;
        }

        Optional<Path> socketOpt = muxClient.resolveSocket(config.owoMuxBin());
        if (!socketOpt.isPresent())
        {
            log.debug("OwO Mux control socket not found; scheduling reconnect");
            scheduleReconnect();
            return;
        }

        Path socket = socketOpt.get();
        long pid = ProcessHandle.current().pid();
        Long adoptSessionId = OwOMuxClient.parseAdoptSessionId(System.getenv(OwOMuxClient.ADOPT_SESSION_ENV));
        OptionalLong sessionIdOpt = muxClient.registerApp(
            socket, config.sessionTitle(), config.sessionFolder(), pid, adoptSessionId);
        if (!sessionIdOpt.isPresent())
        {
            log.debug("OwO Mux not reachable; scheduling reconnect");
            scheduleReconnect();
            return;
        }

        long sessionId = sessionIdOpt.getAsLong();
        OwOMuxClient.StageWatcher watcher;
        try
        {
            watcher = muxClient.createWatchStage(socket, sessionId,
                snapshot -> onStageSnapshot(sessionId, snapshot),
                () -> onWatchStageDisconnected(sessionId));
        }
        catch (IOException ex)
        {
            log.debug("Failed to start OwO Mux watch-stage: {}", ex.getMessage());
            muxClient.releaseApp(socket, sessionId);
            scheduleReconnect();
            return;
        }

        boolean logAtInfo;
        synchronized (bridgeLock)
        {
            if (!started || !config.enableBridge())
            {
                watcher.close();
                muxClient.releaseApp(socket, sessionId);
                return;
            }
            cancelReconnectLocked();
            activeSocket = socket;
            activeSessionId = sessionId;
            stageWatcher = watcher;
            deduplicator.reset();
            logAtInfo = (lastLoggedSessionId != sessionId);
            lastLoggedSessionId = sessionId;
        }

        // Start reading only after session state is published so immediate snapshots or EOF are never missed.
        watcher.start();
        syncChimeMute();
        syncStatusNow();
        ViewerWindowDockManager manager = viewerDockManager;
        if (manager != null)
        {
            manager.dockExistingViewers();
        }
        if (logAtInfo)
        {
            log.info("Connected to OwO Mux as session {}", sessionId);
        }
        else
        {
            log.debug("Reconnected to OwO Mux as session {}", sessionId);
        }
    }

    private void onStageSnapshot(long expectedSessionId, StageDockController.StageSnapshot snapshot)
    {
        if (!started || activeSessionId != expectedSessionId)
        {
            return;
        }
        resetReconnectBackoff();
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
            consecutiveDisconnects++;
            closeWatcherLocked();
            activeSessionId = -1L;
            activeSocket = null;
            lastSnapshot = null;
            deduplicator.reset();
        }

        if (disconnected)
        {
            ViewerWindowDockManager manager = viewerDockManager;
            if (manager != null)
            {
                manager.releaseAll(null, false);
            }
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
        Path socketToRelease;
        long sessionIdToRelease;
        synchronized (bridgeLock)
        {
            cancelReconnectLocked();
            closeWatcherLocked();
            socketToRelease = activeSocket;
            sessionIdToRelease = activeSessionId;
            activeSocket = null;
            activeSessionId = -1L;
            lastLoggedSessionId = -1L;
            consecutiveDisconnects = 0;
            lastSnapshot = null;
            deduplicator.reset();
        }

        ViewerWindowDockManager manager = viewerDockManager;
        if (manager != null)
        {
            manager.releaseAll(socketToRelease, true);
        }
        setConstsExpSoundMuted(false);
        if (socketToRelease != null && sessionIdToRelease > 0L)
        {
            muxClient.releaseApp(socketToRelease, sessionIdToRelease);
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
            long delaySeconds = nextReconnectDelaySeconds(consecutiveDisconnects);
            reconnectFuture = exec.schedule(this::connectIfNeeded, delaySeconds, TimeUnit.SECONDS);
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
        Path socket = activeSocket;
        long sessionId = activeSessionId;
        if (!started || socket == null || sessionId <= 0L)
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

        boolean ok = muxClient.setStatus(socket, sessionId, next.getStatus(), next.getSubtitle());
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
        SwingUtilities.invokeLater(() -> applyDockActionOnEdt(resolveRuneLiteFrame(), action));
    }

    static void applyDockActionToFrame(JFrame frame, StageDockController.DockAction action)
    {
        if (frame == null || action == null || action.getKind() == StageDockController.DockAction.Kind.NONE)
        {
            return;
        }
        SwingUtilities.invokeLater(() -> applyDockActionOnEdt(frame, action));
    }

    private static void applyDockActionOnEdt(JFrame frame, StageDockController.DockAction action)
    {
        if (frame == null || !frame.isDisplayable())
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
                // Never call setVisible(false): OSRS and model viewers keep rendering with instant switching.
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
    }

    private void registerViewerWindowListener()
    {
        try
        {
            AWTEventListener listener = event ->
            {
                ViewerWindowDockManager manager = viewerDockManager;
                if (manager != null)
                {
                    manager.onAwtEvent(event);
                }
            };
            Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.WINDOW_EVENT_MASK);
            viewerWindowListener = listener;
        }
        catch (HeadlessException ex)
        {
            log.debug("Headless environment; skipping AWT viewer window listener registration");
        }
    }

    private void unregisterViewerWindowListener()
    {
        AWTEventListener listener = viewerWindowListener;
        viewerWindowListener = null;
        if (listener != null)
        {
            try
            {
                Toolkit.getDefaultToolkit().removeAWTEventListener(listener);
            }
            catch (HeadlessException ignored)
            {
                // Nothing to unregister in headless environments.
            }
        }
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
