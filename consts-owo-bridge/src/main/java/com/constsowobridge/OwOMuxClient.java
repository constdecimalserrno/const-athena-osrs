package com.constsowobridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Process IPC client for `owo-mux ctl` (external app registration/adoption, status updates, zero-polling watch-stage
 * stream, and session release/close). All failures are caught and logged so RuneLite keeps running smoothly when OwO
 * Mux is absent.
 */
public final class OwOMuxClient
{
    private static final Logger log = LoggerFactory.getLogger(OwOMuxClient.class);

    static final String ADOPT_SESSION_ENV = "OWO_MUX_SESSION_ID";
    private static final String DEFAULT_TITLE = "OSRS";
    private static final String APP_NAME = "RuneLite";
    private static final long COMMAND_TIMEOUT_MS = 3_000L;
    private static final long CLOSE_TIMEOUT_MS = 2_000L;
    private static final long STOP_WAIT_MS = 250L;

    @FunctionalInterface
    interface CommandRunner
    {
        Optional<String> run(List<String> args, long timeoutMs);
    }

    private final CommandRunner commandRunner;

    public OwOMuxClient()
    {
        this.commandRunner = OwOMuxClient::runProcess;
    }

    OwOMuxClient(CommandRunner commandRunner)
    {
        this.commandRunner = commandRunner;
    }

    public Optional<Path> resolveBinary(String overridePath)
    {
        return resolveBinary(overridePath, System.getenv("PATH"), System.getProperty("user.home", ""));
    }

    static Optional<Path> resolveBinary(String overridePath, String pathEnv, String userHome)
    {
        String trimmedOverride = overridePath != null ? overridePath.trim() : "";
        if (!trimmedOverride.isEmpty())
        {
            return executablePath(trimmedOverride);
        }

        if (pathEnv != null && !pathEnv.isEmpty())
        {
            for (String dir : pathEnv.split(File.pathSeparator))
            {
                if (dir == null || dir.trim().isEmpty())
                {
                    continue;
                }
                Optional<Path> candidate = executablePath(dir.trim(), "owo-mux");
                if (candidate.isPresent())
                {
                    return candidate;
                }
            }
        }

        List<Path> fallbacks = new ArrayList<>();
        fallbacks.add(Paths.get("/opt/homebrew/bin/owo-mux"));
        if (userHome != null && !userHome.trim().isEmpty())
        {
            fallbacks.add(Paths.get(userHome.trim(), ".cargo", "bin", "owo-mux"));
            fallbacks.add(Paths.get(userHome.trim(), ".local", "bin", "owo-mux"));
        }
        fallbacks.add(Paths.get("/Applications/OwO Mux.app/Contents/MacOS/owo-mux"));

        for (Path candidate : fallbacks)
        {
            if (isExecutableFile(candidate))
            {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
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

    static List<String> buildRegisterArgs(String binPath, String title, String folder, long pid, Long adoptSessionId)
    {
        String resolvedTitle = (title != null && !title.trim().isEmpty()) ? title.trim() : DEFAULT_TITLE;
        List<String> args = new ArrayList<>();
        args.add(binPath);
        args.add("ctl");
        args.add("session");
        args.add("register-app");
        args.add("--title");
        args.add(resolvedTitle);
        args.add("--app-name");
        args.add(APP_NAME);
        args.add("--pid");
        args.add(Long.toString(pid));
        if (folder != null && !folder.trim().isEmpty())
        {
            args.add("--folder");
            args.add(folder.trim());
        }
        if (adoptSessionId != null && adoptSessionId > 0L)
        {
            args.add("--adopt-session");
            args.add(Long.toString(adoptSessionId));
        }
        return args;
    }

    static List<String> buildSetStatusArgs(String binPath, long sessionId, String status, String subtitle)
    {
        List<String> args = new ArrayList<>();
        args.add(binPath);
        args.add("ctl");
        args.add("session");
        args.add("set-status");
        args.add("--id");
        args.add(Long.toString(sessionId));
        args.add("--status");
        args.add(status);
        if (subtitle != null && !subtitle.trim().isEmpty())
        {
            args.add("--subtitle");
            args.add(subtitle.trim());
        }
        return args;
    }

    static List<String> buildWatchStageArgs(String binPath, long sessionId)
    {
        return List.of(binPath, "ctl", "session", "watch-stage", "--id", Long.toString(sessionId));
    }

    static List<String> buildReleaseAppArgs(String binPath, long sessionId)
    {
        return List.of(binPath, "ctl", "session", "release-app", "--id", Long.toString(sessionId));
    }

    static List<String> buildCloseArgs(String binPath, long sessionId)
    {
        return List.of(binPath, "ctl", "sessions", "close", Long.toString(sessionId));
    }

    static OptionalLong parseSessionId(String stdout)
    {
        if (stdout == null || stdout.trim().isEmpty())
        {
            return OptionalLong.empty();
        }
        try
        {
            JsonElement parsed = new JsonParser().parse(stdout.trim());
            if (parsed == null || !parsed.isJsonObject())
            {
                return OptionalLong.empty();
            }
            JsonObject obj = parsed.getAsJsonObject();
            OptionalLong direct = extractPositiveLong(obj.get("session_id"));
            if (direct.isPresent())
            {
                return direct;
            }
            JsonElement data = obj.get("data");
            if (data != null && data.isJsonObject())
            {
                return extractPositiveLong(data.getAsJsonObject().get("session_id"));
            }
            return OptionalLong.empty();
        }
        catch (JsonParseException | IllegalStateException | UnsupportedOperationException ex)
        {
            return OptionalLong.empty();
        }
    }

    public OptionalLong registerApp(Path bin, String title, String folder, long pid, Long adoptSessionId)
    {
        Optional<String> output = commandRunner.run(
            buildRegisterArgs(bin.toString(), title, folder, pid, adoptSessionId), COMMAND_TIMEOUT_MS);
        return output.map(OwOMuxClient::parseSessionId).orElseGet(OptionalLong::empty);
    }

    public boolean setStatus(Path bin, long sessionId, String status, String subtitle)
    {
        return commandRunner.run(buildSetStatusArgs(bin.toString(), sessionId, status, subtitle), COMMAND_TIMEOUT_MS)
            .isPresent();
    }

    public void releaseApp(Path bin, long sessionId)
    {
        Optional<String> released = commandRunner.run(buildReleaseAppArgs(bin.toString(), sessionId), CLOSE_TIMEOUT_MS);
        if (!released.isPresent())
        {
            closeSession(bin, sessionId);
        }
    }

    public void closeSession(Path bin, long sessionId)
    {
        commandRunner.run(buildCloseArgs(bin.toString(), sessionId), CLOSE_TIMEOUT_MS);
    }

    public StageWatcher createWatchStage(Path bin, long sessionId,
        Consumer<StageDockController.StageSnapshot> onSnapshot, Runnable onDisconnect) throws IOException
    {
        ProcessBuilder builder = new ProcessBuilder(buildWatchStageArgs(bin.toString(), sessionId));
        Process process = builder.start();
        return new StageWatcher(process, onSnapshot, onDisconnect);
    }

    static StageWatcher createWatchStageForProcess(Process process,
        Consumer<StageDockController.StageSnapshot> onSnapshot, Runnable onDisconnect)
    {
        return new StageWatcher(process, onSnapshot, onDisconnect);
    }

    private static Optional<String> runProcess(List<String> args, long timeoutMs)
    {
        Process process = null;
        try
        {
            ProcessBuilder builder = new ProcessBuilder(args);
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            process = builder.start();
            boolean exited = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!exited)
            {
                process.destroyForcibly();
                log.debug("owo-mux command timed out after {}ms: {}", timeoutMs, args);
                return Optional.empty();
            }
            String stdout = readAll(process);
            if (process.exitValue() != 0)
            {
                log.debug("owo-mux command exited {} ({})", process.exitValue(), args);
                return Optional.empty();
            }
            return Optional.of(stdout);
        }
        catch (InterruptedException ex)
        {
            Thread.currentThread().interrupt();
            if (process != null)
            {
                process.destroyForcibly();
            }
            return Optional.empty();
        }
        catch (IOException ex)
        {
            log.debug("owo-mux command failed ({}): {}", args, ex.getMessage());
            return Optional.empty();
        }
    }

    private static String readAll(Process process) throws IOException
    {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)))
        {
            String line;
            while ((line = reader.readLine()) != null)
            {
                if (sb.length() > 0)
                {
                    sb.append('\n');
                }
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private static Optional<Path> executablePath(String first, String... more)
    {
        try
        {
            Path path = Paths.get(first, more);
            return isExecutableFile(path) ? Optional.of(path) : Optional.empty();
        }
        catch (InvalidPathException ex)
        {
            return Optional.empty();
        }
    }

    private static boolean isExecutableFile(Path path)
    {
        return path != null && Files.isRegularFile(path) && Files.isExecutable(path);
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
        private final Process process;
        private final Consumer<StageDockController.StageSnapshot> onSnapshot;
        private final Runnable onDisconnect;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final Thread readerThread;

        private StageWatcher(Process process, Consumer<StageDockController.StageSnapshot> onSnapshot,
            Runnable onDisconnect)
        {
            this.process = process;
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
            try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)))
            {
                String line;
                while (!closed.get() && (line = reader.readLine()) != null)
                {
                    StageDockController.parseJson(line).ifPresent(onSnapshot);
                }
            }
            catch (IOException ex)
            {
                if (!closed.get())
                {
                    log.debug("owo-mux watch-stage stream ended: {}", ex.getMessage());
                }
            }
            finally
            {
                String stderrLine = readFirstStderrLine();
                terminateProcess();
                if (!closed.get())
                {
                    if (stderrLine != null && !stderrLine.isEmpty())
                    {
                        log.debug("owo-mux watch-stage disconnected: {}", stderrLine);
                    }
                    onDisconnect.run();
                }
            }
        }

        private String readFirstStderrLine()
        {
            if (process.getErrorStream() == null)
            {
                return null;
            }
            try
            {
                if (process.getErrorStream().available() <= 0 && process.isAlive())
                {
                    return null;
                }
                try (BufferedReader err = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8)))
                {
                    String line = err.readLine();
                    return line != null ? line.trim() : null;
                }
            }
            catch (IOException ignored)
            {
                return null;
            }
        }

        @Override
        public void close()
        {
            if (closed.compareAndSet(false, true))
            {
                terminateProcess();
            }
        }

        private void terminateProcess()
        {
            if (!process.isAlive())
            {
                return;
            }
            process.destroy();
            try
            {
                if (!process.waitFor(STOP_WAIT_MS, TimeUnit.MILLISECONDS))
                {
                    process.destroyForcibly();
                }
            }
            catch (InterruptedException ex)
            {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
    }
}
