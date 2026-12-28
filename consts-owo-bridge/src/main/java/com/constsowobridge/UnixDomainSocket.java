package com.constsowobridge;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/**
 * Minimal Java 11 macOS Unix domain stream socket over JNA libc. Avoids spawning CLI subprocesses and presents
 * RuneLite's own JVM PID as {@code LOCAL_PEERPID} on OwO Mux's {@code control.sock}.
 */
final class UnixDomainSocket implements Closeable
{
    private static final int AF_UNIX = 1;
    private static final int SOCK_STREAM = 1;
    private static final int SOL_SOCKET = 0xffff;
    private static final int SO_SNDTIMEO = 0x1005;
    private static final int SO_RCVTIMEO = 0x1006;
    private static final int SHUT_RDWR = 2;
    private static final int EINTR = 4;
    private static final int MAX_SUN_PATH_BYTES = 103;
    private static final int SOCKADDR_UN_SIZE = 106;
    private static final int TIMEVAL_SIZE = 16;

    private interface LibC extends Library
    {
        int socket(int domain, int type, int protocol);

        int connect(int fd, byte[] address, int addressLen);

        int setsockopt(int fd, int level, int optname, byte[] optval, int optlen);

        NativeLong write(int fd, byte[] buf, NativeLong count);

        NativeLong read(int fd, byte[] buf, NativeLong count);

        int shutdown(int fd, int how);

        int close(int fd);
    }

    private static volatile LibC cachedLibC;

    private final LibC libc;
    // Guards fd lifetime so close() wakes blocked syscalls via shutdown() and defers libc.close() until inFlight == 0.
    private final Object fdLock = new Object();
    private int fd;
    private int inFlight;
    private boolean closed;

    private UnixDomainSocket(LibC libc, int fd)
    {
        this.libc = libc;
        this.fd = fd;
    }

    static boolean isSupported()
    {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    }

    static UnixDomainSocket connect(Path socketPath, long timeoutMs) throws IOException
    {
        if (!isSupported())
        {
            throw new IOException("Unix domain sockets via macOS libc are only supported on macOS");
        }
        if (socketPath == null)
        {
            throw new IOException("Socket path is null");
        }

        byte[] addr = encodeMacSockAddrUn(socketPath);
        LibC libc = loadLibC();
        int rawFd = libc.socket(AF_UNIX, SOCK_STREAM, 0);
        if (rawFd < 0)
        {
            throw new IOException("socket(AF_UNIX) failed (errno=" + Native.getLastError() + ")");
        }

        UnixDomainSocket sock = new UnixDomainSocket(libc, rawFd);
        try
        {
            if (timeoutMs > 0L)
            {
                sock.setSocketTimeout(SO_SNDTIMEO, timeoutMs);
                sock.setSocketTimeout(SO_RCVTIMEO, timeoutMs);
            }
            int rc = libc.connect(rawFd, addr, addr.length);
            if (rc < 0)
            {
                throw new IOException("connect(" + socketPath + ") failed (errno=" + Native.getLastError() + ")");
            }
            return sock;
        }
        catch (IOException ex)
        {
            sock.close();
            throw ex;
        }
    }

    static byte[] encodeMacSockAddrUn(Path socketPath) throws IOException
    {
        byte[] pathBytes = socketPath.toString().getBytes(StandardCharsets.UTF_8);
        if (pathBytes.length == 0 || pathBytes.length > MAX_SUN_PATH_BYTES)
        {
            throw new IOException("Unix socket path length out of bounds: " + pathBytes.length);
        }
        byte[] addr = new byte[SOCKADDR_UN_SIZE];
        addr[0] = (byte) (2 + pathBytes.length + 1);
        addr[1] = (byte) AF_UNIX;
        System.arraycopy(pathBytes, 0, addr, 2, pathBytes.length);
        return addr;
    }

    static byte[] encodeTimeval(long timeoutMs)
    {
        long clamped = Math.max(0L, timeoutMs);
        long sec = clamped / 1000L;
        int usec = (int) ((clamped % 1000L) * 1000L);
        return ByteBuffer.allocate(TIMEVAL_SIZE)
            .order(ByteOrder.nativeOrder())
            .putLong(sec)
            .putInt(usec)
            .putInt(0)
            .array();
    }

    void setReadTimeout(long timeoutMs) throws IOException
    {
        setSocketTimeout(SO_RCVTIMEO, timeoutMs);
    }

    private void setSocketTimeout(int optName, long timeoutMs) throws IOException
    {
        int currentFd = acquireFd();
        if (currentFd < 0)
        {
            throw new IOException("Socket is closed");
        }
        try
        {
            byte[] tv = encodeTimeval(timeoutMs);
            int rc = libc.setsockopt(currentFd, SOL_SOCKET, optName, tv, tv.length);
            if (rc < 0)
            {
                throw new IOException("setsockopt(" + optName + ") failed (errno=" + Native.getLastError() + ")");
            }
        }
        finally
        {
            releaseFd();
        }
    }

    void writeAll(byte[] data) throws IOException
    {
        int offset = 0;
        while (offset < data.length)
        {
            int currentFd = acquireFd();
            if (currentFd < 0)
            {
                throw new IOException("Socket is closed");
            }
            long written;
            int err = 0;
            try
            {
                byte[] slice = offset == 0 ? data : Arrays.copyOfRange(data, offset, data.length);
                written = libc.write(currentFd, slice, new NativeLong(slice.length)).longValue();
                if (written < 0L)
                {
                    err = Native.getLastError();
                }
            }
            finally
            {
                releaseFd();
            }
            if (written < 0L)
            {
                if (err == EINTR)
                {
                    continue;
                }
                throw new IOException("write() failed (errno=" + err + ")");
            }
            if (written == 0L)
            {
                throw new IOException("write() returned 0 bytes");
            }
            offset += (int) written;
        }
    }

    InputStream inputStream()
    {
        return new InputStream()
        {
            private final byte[] oneByte = new byte[1];

            @Override
            public int read() throws IOException
            {
                int n = read(oneByte, 0, 1);
                return n < 0 ? -1 : (oneByte[0] & 0xff);
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException
            {
                if (len == 0)
                {
                    return 0;
                }
                byte[] buf = (off == 0 && len == b.length) ? b : new byte[len];
                while (true)
                {
                    int currentFd = acquireFd();
                    if (currentFd < 0)
                    {
                        return -1;
                    }
                    long n;
                    int err = 0;
                    try
                    {
                        n = libc.read(currentFd, buf, new NativeLong(len)).longValue();
                        if (n < 0L)
                        {
                            err = Native.getLastError();
                        }
                    }
                    finally
                    {
                        releaseFd();
                    }
                    if (n < 0L)
                    {
                        if (err == EINTR)
                        {
                            continue;
                        }
                        if (isClosed())
                        {
                            return -1;
                        }
                        throw new IOException("read() failed (errno=" + err + ")");
                    }
                    if (n == 0L)
                    {
                        return -1;
                    }
                    int count = (int) n;
                    if (buf != b)
                    {
                        System.arraycopy(buf, 0, b, off, count);
                    }
                    return count;
                }
            }
        };
    }

    @Override
    public void close()
    {
        int fdToShutdown = -1;
        int fdToClose = -1;
        synchronized (fdLock)
        {
            if (closed)
            {
                return;
            }
            closed = true;
            if (fd >= 0)
            {
                fdToShutdown = fd;
                if (inFlight == 0)
                {
                    fdToClose = fd;
                    fd = -1;
                }
            }
        }
        if (fdToShutdown >= 0)
        {
            libc.shutdown(fdToShutdown, SHUT_RDWR);
        }
        if (fdToClose >= 0)
        {
            libc.close(fdToClose);
        }
    }

    private int acquireFd()
    {
        synchronized (fdLock)
        {
            if (closed || fd < 0)
            {
                return -1;
            }
            inFlight++;
            return fd;
        }
    }

    private void releaseFd()
    {
        int fdToClose = -1;
        synchronized (fdLock)
        {
            inFlight--;
            if (closed && inFlight == 0 && fd >= 0)
            {
                fdToClose = fd;
                fd = -1;
            }
        }
        if (fdToClose >= 0)
        {
            libc.close(fdToClose);
        }
    }

    private boolean isClosed()
    {
        synchronized (fdLock)
        {
            return closed;
        }
    }

    private static LibC loadLibC() throws IOException
    {
        LibC instance = cachedLibC;
        if (instance != null)
        {
            return instance;
        }
        try
        {
            instance = Native.load("c", LibC.class);
            cachedLibC = instance;
            return instance;
        }
        catch (UnsatisfiedLinkError | RuntimeException ex)
        {
            throw new IOException("Failed to load macOS libc via JNA: " + ex.getMessage(), ex);
        }
    }
}
