package com.constsowobridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Direct JSON-RPC 2.0 Unix domain socket client for OwO Mux's {@code control.sock} ({@code ctl/call} and streaming
 * {@code ctl/watch_stage}). All failures are caught and logged so RuneLite keeps running smoothly when OwO Mux is
 * absent.
 */
public final class OwOMuxClient
{
    private static final Logger log = LoggerFactory.getLogger(OwOMuxClient.class);

    static final String ADOPT_SESSION_ENV = "OWO_MUX_SESSION_ID";
    private static final String DEFAULT_TITLE = "OSRS";
    private static final String APP_NAME = "RuneLite";
    private static final long COMMAND_TIMEOUT_MS = 3_000L;
    private static final long CLOSE_TIMEOUT_MS = 2_000L;

    @FunctionalInterface
    interface RpcTransport
    {
        Optional<String> sendRequest(Path socketPath, String requestLine, long timeoutMs);
    }

    @FunctionalInterface
    interface WatchStageFactory
    {
        StageWatcher create(Path socketPath, long sessionId,
            Consumer<StageDockController.StageSnapshot> onSnapshot, Consumer<Boolean> onDisconnect) throws IOException;
    }

    private final RpcTransport rpcTransport;
    private final WatchStageFactory watchStageFactory;

    public OwOMuxClient()
    {
        this(OwOMuxClient::sendSocketRequest, OwOMuxClient::openSocketWatchStage);
    }

    OwOMuxClient(RpcTransport rpcTransport)
    {
        this(rpcTransport, OwOMuxClient::openSocketWatchStage);
    }

    OwOMuxClient(RpcTransport rpcTransport, WatchStageFactory watchStageFactory)
    {
        this.rpcTransport = rpcTransport;
        this.watchStageFactory = watchStageFactory;
    }

    public Optional<Path> resolveSocket(String overridePath)
    {
        return resolveSocket(overridePath, System.getProperty("user.home", ""));
    }

    static Optional<Path> resolveSocket(String overridePath, String userHome)
    {
        String trimmedOverride = overridePath != null ? overridePath.trim() : "";
        if (!trimmedOverride.isEmpty())
        {
            Optional<Path> override = tryPath(trimmedOverride);
            if (override.isPresent())
            {
                Path candidate = override.get();
                // Keep backward compatibility if a user still has an executable owo-mux binary path saved in config.
                boolean looksLikeLegacyBinary = !trimmedOverride.endsWith(".sock")
                    && Files.isRegularFile(candidate) && Files.isExecutable(candidate);
                if (!looksLikeLegacyBinary)
                {
                    return isUsableSocketPath(candidate) ? Optional.of(candidate) : Optional.empty();
                }
            }
            else
            {
                return Optional.empty();
            }
        }

        if (userHome == null || userHome.trim().isEmpty())
        {
            return Optional.empty();
        }
        Path defaultSocket = Paths.get(userHome.trim(), "Library", "Application Support", "owo", "mux", "control.sock");
        return isUsableSocketPath(defaultSocket) ? Optional.of(defaultSocket) : Optional.empty();
    }

    static Long parseAdoptSessionId(String raw)
    {
        if (raw == null)
        {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty())
        {
            return null;
        }
        try
        {
            long parsed = Long.parseLong(trimmed);
            return parsed > 0L ? parsed : null;
        }
        catch (NumberFormatException ex)
        {
            return null;
        }
    }

    static String buildRegisterRequest(String title, String folder, long pid, Long adoptSessionId, String windowKey)
    {
        String resolvedTitle = (title != null && !title.trim().isEmpty()) ? title.trim() : DEFAULT_TITLE;
        JsonObject args = new JsonObject();
        args.addProperty("title", resolvedTitle);
        args.addProperty("app_name", APP_NAME);
        args.addProperty("pid", pid);
        if (windowKey != null && !windowKey.trim().isEmpty())
        {
            args.addProperty("window_key", windowKey.trim());
        }
        if (folder != null && !folder.trim().isEmpty())
        {
            args.addProperty("folder", folder.trim());
        }
        if (adoptSessionId != null && adoptSessionId > 0L)
        {
            args.addProperty("adopt_session_id", adoptSessionId);
        }
        return buildCtlCallRequest("register_external_app_session", args);
    }

    static String buildSetStatusRequest(long sessionId, String status, String subtitle)
    {
        JsonObject args = new JsonObject();
        args.addProperty("session_id", sessionId);
        args.addProperty("status", status);
        if (subtitle != null && !subtitle.trim().isEmpty())
        {
            args.addProperty("subtitle", subtitle.trim());
        }
        return buildCtlCallRequest("set_session_status", args);
    }

    static String buildFocusSessionRequest(long sessionId, boolean activate)
    {
        JsonObject args = new JsonObject();
        args.addProperty("session_id", sessionId);
        args.addProperty("activate", activate);
        return buildCtlCallRequest("focus_session", args);
    }

    static String buildReleaseAppRequest(long sessionId)
    {
        JsonObject args = new JsonObject();
        args.addProperty("session_id", sessionId);
        return buildCtlCallRequest("release_external_app_session", args);
    }

    static String buildCloseSessionRequest(long sessionId)
    {
        JsonObject args = new JsonObject();
        args.addProperty("session_id", sessionId);
        return buildCtlCallRequest("close_session", args);
    }

    static String buildWatchStageRequest(long sessionId)
    {
        JsonObject params = new JsonObject();
        params.addProperty("session_id", sessionId);

        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("id", 1);
        req.addProperty("method", "ctl/watch_stage");
        req.add("params", params);
        return req.toString();
    }

    private static String buildCtlCallRequest(String toolName, JsonObject arguments)
    {
        JsonObject params = new JsonObject();
        params.addProperty("name", toolName);
        params.add("arguments", arguments);

        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("id", 1);
        req.addProperty("method", "ctl/call");
        req.add("params", params);
        return req.toString();
    }

    static OptionalLong parseSessionId(String jsonLine)
    {
        Optional<JsonObject> parsed = parseJsonObject(jsonLine);
        if (!parsed.isPresent())
        {
            return OptionalLong.empty();
        }
        JsonObject obj = parsed.get();
        if (hasJsonRpcError(obj))
        {
            return OptionalLong.empty();
        }
        JsonElement result = obj.get("result");
        if (result != null && result.isJsonObject())
        {
            return extractPositiveLong(result.getAsJsonObject().get("session_id"));
        }
        return OptionalLong.empty();
    }

    static boolean isSuccessResponse(String jsonLine)
    {
        Optional<JsonObject> parsed = parseJsonObject(jsonLine);
        if (!parsed.isPresent())
        {
            return false;
        }
        JsonObject obj = parsed.get();
        return !hasJsonRpcError(obj) && obj.has("result");
    }

    public OptionalLong registerApp(Path socketPath, String title, String folder, long pid, Long adoptSessionId)
    {
        return registerApp(socketPath, title, folder, pid, adoptSessionId, null);
    }

    public OptionalLong registerApp(Path socketPath, String title, String folder, long pid,
        Long adoptSessionId, String windowKey)
    {
        String request = buildRegisterRequest(title, folder, pid, adoptSessionId, windowKey);
        Optional<String> response = rpcTransport.sendRequest(socketPath, request, COMMAND_TIMEOUT_MS);
        return response.map(OwOMuxClient::parseSessionId).orElseGet(OptionalLong::empty);
    }

    public boolean setStatus(Path socketPath, long sessionId, String status, String subtitle)
    {
        String request = buildSetStatusRequest(sessionId, status, subtitle);
        return rpcTransport.sendRequest(socketPath, request, COMMAND_TIMEOUT_MS)
            .map(OwOMuxClient::isSuccessResponse)
            .orElse(false);
    }

    public boolean focusSession(Path socketPath, long sessionId, boolean activate)
    {
        String request = buildFocusSessionRequest(sessionId, activate);
        return rpcTransport.sendRequest(socketPath, request, COMMAND_TIMEOUT_MS)
            .map(OwOMuxClient::isSuccessResponse)
            .orElse(false);
    }

    public void releaseApp(Path socketPath, long sessionId)
    {
        boolean released = rpcTransport.sendRequest(socketPath, buildReleaseAppRequest(sessionId), CLOSE_TIMEOUT_MS)
            .map(OwOMuxClient::isSuccessResponse)
            .orElse(false);
        if (!released)
        {
            closeSession(socketPath, sessionId);
        }
    }

    public void closeSession(Path socketPath, long sessionId)
    {
        rpcTransport.sendRequest(socketPath, buildCloseSessionRequest(sessionId), CLOSE_TIMEOUT_MS);
    }

    public StageWatcher createWatchStage(Path socketPath, long sessionId,
        Consumer<StageDockController.StageSnapshot> onSnapshot, Runnable onDisconnect) throws IOException
    {
        return createWatchStage(socketPath, sessionId, onSnapshot, cleanEof -> onDisconnect.run());
    }

    public StageWatcher createWatchStage(Path socketPath, long sessionId,
        Consumer<StageDockController.StageSnapshot> onSnapshot, Consumer<Boolean> onDisconnect) throws IOException
    {
        return watchStageFactory.create(socketPath, sessionId, onSnapshot, onDisconnect);
    }

    static StageWatcher createWatchStageForStream(BufferedReader reader, Closeable closeable,
        Consumer<StageDockController.StageSnapshot> onSnapshot, Runnable onDisconnect)
    {
        return createWatchStageForStream(reader, closeable, onSnapshot, cleanEof -> onDisconnect.run());
    }

    static StageWatcher createWatchStageForStream(BufferedReader reader, Closeable closeable,
        Consumer<StageDockController.StageSnapshot> onSnapshot, Consumer<Boolean> onDisconnect)
    {
        return new StageWatcher(reader, closeable, null, onSnapshot, onDisconnect);
    }

    private static StageWatcher openSocketWatchStage(Path socketPath, long sessionId,
        Consumer<StageDockController.StageSnapshot> onSnapshot, Consumer<Boolean> onDisconnect) throws IOException
    {
        UnixDomainSocket socket = UnixDomainSocket.connect(socketPath, COMMAND_TIMEOUT_MS);
        try
        {
            String requestLine = buildWatchStageRequest(sessionId) + "\n";
            socket.writeAll(requestLine.getBytes(StandardCharsets.UTF_8));
            BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.inputStream(), StandardCharsets.UTF_8));
            return new StageWatcher(reader, socket, () -> clearReadTimeout(socket), onSnapshot, onDisconnect);
        }
        catch (IOException ex)
        {
            socket.close();
            throw ex;
        }
    }

    private static void clearReadTimeout(UnixDomainSocket socket)
    {
        try
        {
            socket.setReadTimeout(0L);
        }
        catch (IOException ex)
        {
            log.debug("Failed to clear watch-stage read timeout: {}", ex.getMessage());
        }
    }

    private static Optional<String> sendSocketRequest(Path socketPath, String requestLine, long timeoutMs)
    {
        try (UnixDomainSocket socket = UnixDomainSocket.connect(socketPath, timeoutMs))
        {
            socket.writeAll((requestLine + "\n").getBytes(StandardCharsets.UTF_8));
            try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.inputStream(), StandardCharsets.UTF_8)))
            {
                String responseLine = reader.readLine();
                if (responseLine == null || responseLine.trim().isEmpty())
                {
                    return Optional.empty();
                }
                if (isJsonRpcErrorLine(responseLine))
                {
                    log.debug("OwO Mux RPC returned error: {}", responseLine);
                }
                return Optional.of(responseLine);
            }
        }
        catch (IOException ex)
        {
            log.debug("OwO Mux socket request failed ({}): {}", socketPath, ex.getMessage());
            return Optional.empty();
        }
    }

    private static Optional<JsonObject> parseJsonObject(String jsonLine)
    {
        if (jsonLine == null || jsonLine.trim().isEmpty())
        {
            return Optional.empty();
        }
        try
        {
            JsonElement parsed = new JsonParser().parse(jsonLine.trim());
            if (parsed == null || !parsed.isJsonObject())
            {
                return Optional.empty();
            }
            return Optional.of(parsed.getAsJsonObject());
        }
        catch (JsonParseException | IllegalStateException | UnsupportedOperationException ex)
        {
            return Optional.empty();
        }
    }

    private static boolean hasJsonRpcError(JsonObject obj)
    {
        JsonElement err = obj.get("error");
        return err != null && !err.isJsonNull();
    }

    private static boolean isJsonRpcErrorLine(String line)
    {
        return parseJsonObject(line).map(OwOMuxClient::hasJsonRpcError).orElse(false);
    }

    private static Optional<Path> tryPath(String raw)
    {
        try
        {
            return Optional.of(Paths.get(raw));
        }
        catch (InvalidPathException ex)
        {
            return Optional.empty();
        }
    }

    private static boolean isUsableSocketPath(Path path)
    {
        return path != null && Files.exists(path) && !Files.isDirectory(path);
    }

    private static OptionalLong extractPositiveLong(JsonElement element)
    {
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive())
        {
            return OptionalLong.empty();
        }
        try
        {
            long value = element.getAsLong();
            return value > 0L ? OptionalLong.of(value) : OptionalLong.empty();
        }
        catch (NumberFormatException | UnsupportedOperationException ex)
        {
            return OptionalLong.empty();
        }
    }

    public static final class StageWatcher implements Closeable
    {
        private final BufferedReader reader;
        private final Closeable closeable;
        private final Runnable onFirstLine;
        private final Consumer<StageDockController.StageSnapshot> onSnapshot;
        private final Consumer<Boolean> onDisconnect;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final Thread readerThread;

        private StageWatcher(BufferedReader reader, Closeable closeable, Runnable onFirstLine,
            Consumer<StageDockController.StageSnapshot> onSnapshot, Consumer<Boolean> onDisconnect)
        {
            this.reader = reader;
            this.closeable = closeable;
            this.onFirstLine = onFirstLine;
            this.onSnapshot = onSnapshot;
            this.onDisconnect = onDisconnect;
            this.readerThread = new Thread(this::readLoop, "owo-mux-watch-stage");
            this.readerThread.setDaemon(true);
        }

        public void start()
        {
            readerThread.start();
        }

        private void readLoop()
        {
            boolean firstLine = true;
            boolean cleanEof = false;
            try
            {
                String line;
                while (!closed.get() && (line = reader.readLine()) != null)
                {
                    if (firstLine)
                    {
                        firstLine = false;
                        if (isJsonRpcErrorLine(line))
                        {
                            log.debug("OwO Mux watch-stage rejected: {}", line);
                            return;
                        }
                        if (onFirstLine != null)
                        {
                            onFirstLine.run();
                        }
                    }
                    StageDockController.parseJson(line).ifPresent(onSnapshot);
                }
                cleanEof = !closed.get();
            }
            catch (IOException ex)
            {
                if (!closed.get())
                {
                    log.debug("OwO Mux watch-stage stream ended: {}", ex.getMessage());
                }
            }
            finally
            {
                closeQuietly();
                if (!closed.get())
                {
                    onDisconnect.accept(cleanEof);
                }
            }
        }

        @Override
        public void close()
        {
            if (closed.compareAndSet(false, true))
            {
                closeQuietly();
            }
        }

        private void closeQuietly()
        {
            try
            {
                closeable.close();
            }
            catch (IOException ignored)
            {
                // Best-effort close on disconnect/teardown.
            }
        }
    }
}
