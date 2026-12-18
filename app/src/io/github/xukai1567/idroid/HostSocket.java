// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;

/**
 * A connection to one of ikernel's Unix sockets in the app's private directory: the panel
 * link (--panel-socket) or the speaker's (--audio-socket). Only this app's processes can
 * make a socket there, and the peer is checked to be this app's user as well. It reads as
 * a TCP socket does: with a timeout set, a read that waits longer throws
 * SocketTimeoutException (LocalSocket's own timeout gives a plain IOException, which cannot
 * be told from a closed connection).
 */
final class HostSocket implements Closeable {
    private final LocalSocket socket;
    private final InputStream in;
    private volatile int timeoutMs;

    private HostSocket(LocalSocket socket) throws IOException {
        this.socket = socket;
        this.in = new TimedInput(socket.getInputStream(), socket.getFileDescriptor());
    }

    /** Connects to the socket at path, or throws: none there, nobody listening, or not this app's. */
    static HostSocket connect(File path) throws IOException {
        LocalSocket s = new LocalSocket(LocalSocket.SOCKET_STREAM);
        try {
            s.connect(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            if (s.getPeerCredentials().getUid() != android.os.Process.myUid())
                throw new IOException("another user's socket: " + path);
            return new HostSocket(s);
        } catch (IOException | RuntimeException e) {
            try { s.close(); } catch (IOException ignored) { }
            throw e;
        }
    }

    InputStream getInputStream() {
        return in;
    }

    OutputStream getOutputStream() throws IOException {
        return socket.getOutputStream();
    }

    /** How long a read waits before SocketTimeoutException, in milliseconds; 0: for ever. */
    void setSoTimeout(int ms) {
        timeoutMs = Math.max(0, ms);
    }

    /** Ends the connection, also for a thread blocked reading it (a close alone wakes none). */
    @Override
    public void close() throws IOException {
        try { socket.shutdownInput(); } catch (IOException ignored) { }
        try { socket.shutdownOutput(); } catch (IOException ignored) { }
        socket.close();
    }

    private final class TimedInput extends InputStream {
        private final InputStream in;
        private final FileDescriptor fd;
        // Each link has a single reader. Only the speaker uses timed reads,
        // up to 10 ms of PCM at a time; reuse its poll storage per connection.
        private StructPollfd[] poll;

        TimedInput(InputStream in, FileDescriptor fd) {
            this.in = in;
            this.fd = fd;
        }

        @Override
        public int read() throws IOException {
            await();
            return in.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            await();
            return in.read(b, off, len);
        }

        @Override
        public int available() throws IOException {
            return in.available();
        }

        @Override
        public void close() throws IOException {
            HostSocket.this.close();
        }

        /** Returns once there is something to read (or the end), or throws when the timeout passes first. */
        private void await() throws IOException {
            int timeout = timeoutMs;
            if (timeout <= 0) return;
            long deadline = android.os.SystemClock.uptimeMillis() + timeout;
            if (poll == null) {
                StructPollfd p = new StructPollfd();
                p.fd = fd;
                p.events = (short) OsConstants.POLLIN;
                poll = new StructPollfd[]{p};
            }
            while (true) {
                int left = (int) (deadline - android.os.SystemClock.uptimeMillis());
                if (left <= 0) throw new SocketTimeoutException();
                try {
                    poll[0].revents = 0;
                    if (Os.poll(poll, left) > 0) return;
                } catch (ErrnoException e) {
                    if (e.errno == OsConstants.EINTR) continue;
                    throw new IOException(e);
                }
            }
        }
    }
}
