package com.constsowobridge;

import java.awt.AWTEvent;
import java.awt.Frame;
import java.awt.Window;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.swing.JFrame;
import net.runelite.client.ui.ContainableFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tracks secondary {@code consts-Models:} {@link JFrame} viewer windows and docks each as its own OwO Mux session
 * using a unique {@code window_key} under the same RuneLite PID. Leaves {@code consts-models} untouched.
 */
final class ViewerWindowDockManager
{
    private static final Logger log = LoggerFactory.getLogger(ViewerWindowDockManager.class);

    static final String VIEWER_TITLE_PREFIX = "consts-Models:";
    static final String WINDOW_KEY_PREFIX = "consts-models:";
    static final long DEFAULT_DISPOSE_GRACE_MS = 150L;

    private final OwOMuxClient muxClient;
    private final Supplier<ScheduledExecutorService> executorSupplier;
    private final Supplier<Path> activeSocketSupplier;
    private final Supplier<Boolean> dockEnabledSupplier;
    private final Supplier<String> sessionFolderSupplier;
    private final Supplier<JFrame> mainFrameSupplier;
    private final BiConsumer<JFrame, StageDockController.DockAction> dockActionApplier;
    private final Consumer<JFrame> frameDisposer;
    private final long disposeGraceMs;

    private final Object lock = new Object();
    private final Map<JFrame, DockedViewer> dockedByFrame = new IdentityHashMap<>();
    private final AtomicLong nextWindowId = new AtomicLong(0L);

    ViewerWindowDockManager(
        OwOMuxClient muxClient,
        Supplier<ScheduledExecutorService> executorSupplier,
        Supplier<Path> activeSocketSupplier,
        Supplier<Boolean> dockEnabledSupplier,
        Supplier<String> sessionFolderSupplier,
        Supplier<JFrame> mainFrameSupplier,
        BiConsumer<JFrame, StageDockController.DockAction> dockActionApplier,
        Consumer<JFrame> frameDisposer,
        long disposeGraceMs)
    {
        this.muxClient = muxClient;
        this.executorSupplier = executorSupplier;
        this.activeSocketSupplier = activeSocketSupplier;
        this.dockEnabledSupplier = dockEnabledSupplier;
        this.sessionFolderSupplier = sessionFolderSupplier;
        this.mainFrameSupplier = mainFrameSupplier;
        this.dockActionApplier = dockActionApplier;
        this.frameDisposer = frameDisposer;
        this.disposeGraceMs = Math.max(0L, disposeGraceMs);
    }

    static boolean isViewerFrame(Window window, JFrame mainFrame)
    {
        if (!(window instanceof JFrame) || window == mainFrame || window instanceof ContainableFrame)
        {
            return false;
        }
        String title = ((JFrame) window).getTitle();
        return title != null && title.startsWith(VIEWER_TITLE_PREFIX);
    }

    static String extractSessionTitle(String frameTitle)
    {
        if (frameTitle == null || !frameTitle.startsWith(VIEWER_TITLE_PREFIX))
        {
            return "Model";
        }
        String trimmed = frameTitle.substring(VIEWER_TITLE_PREFIX.length()).trim();
        return trimmed.isEmpty() ? "Model" : trimmed;
    }

    void onAwtEvent(AWTEvent event)
    {
        if (!(event instanceof WindowEvent))
        {
            return;
        }
        WindowEvent windowEvent = (WindowEvent) event;
        Window window = windowEvent.getWindow();
        if (windowEvent.getID() == WindowEvent.WINDOW_OPENED)
        {
            if (isViewerFrame(window, mainFrameSupplier.get()))
            {
                dockViewer((JFrame) window, true);
            }
        }
        else if (windowEvent.getID() == WindowEvent.WINDOW_CLOSED)
        {
            if (window instanceof JFrame)
            {
                onViewerClosed((JFrame) window);
            }
        }
    }

    void dockExistingViewers()
    {
        JFrame mainFrame = mainFrameSupplier.get();
        for (Frame frame : Frame.getFrames())
        {
            if (frame.isDisplayable() && frame.isShowing() && isViewerFrame(frame, mainFrame))
            {
                dockViewer((JFrame) frame, false);
            }
        }
    }

    void dockViewer(JFrame frame, boolean focusOnRegister)
    {
        if (activeSocketSupplier.get() == null)
        {
            return;
        }
        synchronized (lock)
        {
            if (dockedByFrame.containsKey(frame))
            {
                return;
            }
        }
        String title = extractSessionTitle(frame.getTitle());
        submit(() -> registerAndWatchViewer(frame, title, focusOnRegister));
    }

    private void registerAndWatchViewer(JFrame frame, String title, boolean focusOnRegister)
    {
        Path socket = activeSocketSupplier.get();
        if (socket == null || !frame.isDisplayable())
        {
            return;
        }
        synchronized (lock)
        {
            if (dockedByFrame.containsKey(frame))
            {
                return;
            }
        }

        String windowKey = WINDOW_KEY_PREFIX + nextWindowId.incrementAndGet();
        long pid = ProcessHandle.current().pid();
        OptionalLong sessionIdOpt = muxClient.registerApp(
            socket, title, sessionFolderSupplier.get(), pid, null, windowKey);
        if (!sessionIdOpt.isPresent())
        {
            log.debug("Failed to register viewer window '{}' with OwO Mux", title);
            return;
        }

        long sessionId = sessionIdOpt.getAsLong();
        OwOMuxClient.StageWatcher watcher;
        try
        {
            watcher = muxClient.createWatchStage(socket, sessionId,
                snapshot -> onViewerSnapshot(frame, sessionId, snapshot),
                cleanEof -> onViewerWatchDisconnected(frame, sessionId, cleanEof));
        }
        catch (IOException ex)
        {
            log.debug("Failed to watch stage for viewer session {}: {}", sessionId, ex.getMessage());
            muxClient.releaseApp(socket, sessionId);
            return;
        }

        DockedViewer docked = new DockedViewer(frame, sessionId, watcher);
        boolean registered = false;
        synchronized (lock)
        {
            if (activeSocketSupplier.get() != null && frame.isDisplayable() && !dockedByFrame.containsKey(frame))
            {
                dockedByFrame.put(frame, docked);
                registered = true;
            }
        }
        if (!registered)
        {
            watcher.close();
            muxClient.releaseApp(socket, sessionId);
            return;
        }

        watcher.start();
        if (focusOnRegister)
        {
            muxClient.focusSession(socket, sessionId, true);
        }
        log.debug("Docked viewer '{}' as OwO Mux session {} ({})", title, sessionId, windowKey);
    }

    private void onViewerSnapshot(JFrame frame, long expectedSessionId, StageDockController.StageSnapshot snapshot)
    {
        DockedViewer docked;
        synchronized (lock)
        {
            docked = dockedByFrame.get(frame);
            if (docked == null || docked.sessionId != expectedSessionId)
            {
                return;
            }
            docked.lastSnapshot = snapshot;
        }
        dockActionApplier.accept(frame, StageDockController.decide(snapshot, dockEnabledSupplier.get()));
    }

    private void onViewerClosed(JFrame frame)
    {
        DockedViewer removed;
        synchronized (lock)
        {
            removed = dockedByFrame.remove(frame);
        }
        if (removed == null)
        {
            return;
        }
        removed.watcher.close();
        Path socket = activeSocketSupplier.get();
        if (socket != null)
        {
            submit(() -> muxClient.releaseApp(socket, removed.sessionId));
        }
    }

    private void onViewerWatchDisconnected(JFrame frame, long expectedSessionId, boolean cleanEof)
    {
        Runnable handleEof = () -> handleViewerWatchEof(frame, expectedSessionId, cleanEof);
        if (disposeGraceMs > 0L)
        {
            schedule(handleEof, disposeGraceMs);
        }
        else
        {
            submit(handleEof);
        }
    }

    private void handleViewerWatchEof(JFrame frame, long expectedSessionId, boolean cleanEof)
    {
        DockedViewer removed;
        synchronized (lock)
        {
            DockedViewer current = dockedByFrame.get(frame);
            if (current == null || current.sessionId != expectedSessionId)
            {
                return;
            }
            removed = dockedByFrame.remove(frame);
        }
        removed.watcher.close();

        if (cleanEof && removed.lastSnapshot != null && activeSocketSupplier.get() != null)
        {
            frameDisposer.accept(frame);
        }
        else
        {
            dockActionApplier.accept(frame, StageDockController.DockAction.releaseTop());
        }
    }

    private void submit(Runnable task)
    {
        ScheduledExecutorService exec = executorSupplier.get();
        if (exec == null || exec.isShutdown())
        {
            return;
        }
        try
        {
            exec.execute(task);
        }
        catch (RejectedExecutionException ignored)
        {
            // Executor is shutting down; plugin teardown handles remaining cleanup.
        }
    }

    private void schedule(Runnable task, long delayMs)
    {
        ScheduledExecutorService exec = executorSupplier.get();
        if (exec == null || exec.isShutdown())
        {
            return;
        }
        try
        {
            exec.schedule(task, delayMs, TimeUnit.MILLISECONDS);
        }
        catch (RejectedExecutionException ignored)
        {
            // Executor is shutting down; plugin teardown handles remaining cleanup.
        }
    }

    void onDockPreferenceChanged(boolean dockEnabled)
    {
        List<DockedViewer> snapshot;
        synchronized (lock)
        {
            snapshot = new ArrayList<>(dockedByFrame.values());
        }
        for (DockedViewer docked : snapshot)
        {
            if (!dockEnabled)
            {
                dockActionApplier.accept(docked.frame, StageDockController.DockAction.releaseTop());
            }
            else if (docked.lastSnapshot != null)
            {
                dockActionApplier.accept(docked.frame, StageDockController.decide(docked.lastSnapshot, true));
            }
        }
    }

    void releaseAll(Path socketToRelease, boolean releaseSessionsOnServer)
    {
        List<DockedViewer> toRelease;
        synchronized (lock)
        {
            toRelease = new ArrayList<>(dockedByFrame.values());
            dockedByFrame.clear();
        }
        for (DockedViewer docked : toRelease)
        {
            docked.watcher.close();
            dockActionApplier.accept(docked.frame, StageDockController.DockAction.releaseTop());
            if (releaseSessionsOnServer && socketToRelease != null)
            {
                muxClient.releaseApp(socketToRelease, docked.sessionId);
            }
        }
    }

    private static final class DockedViewer
    {
        private final JFrame frame;
        private final long sessionId;
        private final OwOMuxClient.StageWatcher watcher;
        private volatile StageDockController.StageSnapshot lastSnapshot;

        private DockedViewer(JFrame frame, long sessionId, OwOMuxClient.StageWatcher watcher)
        {
            this.frame = frame;
            this.sessionId = sessionId;
            this.watcher = watcher;
        }
    }
}
