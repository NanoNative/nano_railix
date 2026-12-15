package dev.nanonative.railix.mesh.peer;

import dev.nanonative.railix.mesh.MeshErrors;

import java.io.Closeable;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * Owns the framed streams for one connected peer socket.
 * The session reads throughout and writes during the handshake. The queued writer
 * takes over writes after the handshake. Either direction can close the socket.
 */
final class PeerChannel implements Closeable {
    static final long WRITE_NANOS = TimeUnit.SECONDS.toNanos(2);

    private final Socket socket;
    private final InputStream input;
    private final DataOutputStream output;
    private final ByteBuffer readHeader = ByteBuffer.allocate(Integer.BYTES);

    /**
     * Ownership of the connected socket transfers on successful construction. Close it through this channel.
     * @throws IOException if the socket is closed or its streams cannot be opened
     */
    PeerChannel(final Socket socket) throws IOException {
        this.socket = Objects.requireNonNull(socket, "socket");
        if (socket.isClosed()) {
            throw new SocketException(MeshErrors.SOCKET_CLOSED);
        }
        input = socket.getInputStream();
        output = new DataOutputStream(socket.getOutputStream());
    }

    /** Reads one frame using a caller-reserved buffer. An incomplete frame closes the channel. */
    FrameRead read(final int bodyLimit, final IntFunction<byte[]> reserveBody)
            throws IOException, InterruptedException {
        final int limit = PeerFrames.checkedBodyLimit(bodyLimit);
        Objects.requireNonNull(reserveBody, "reserveBody");
        throwIfInterrupted();

        final FrameRead result;
        try {
            result = PeerFrames.read(input, readHeader, limit, reserveBody);
        } catch (final IOException | RuntimeException failure) {
            closeAfterFailure(failure);
            throw failure;
        }
        if (result instanceof FrameReadStatus) {
            close();
        }
        return result;
    }

    /** Writes one handshake frame. The caller keeps the body stable until this call returns. */
    boolean write(final byte[] body, final int bodyLimit) throws IOException, InterruptedException {
        throwIfInterrupted();
        return writeFrame(body, bodyLimit);
    }

    /** Prepares the final body for the queued writer. A zero-length body skips the write. */
    boolean writeBefore(final Supplier<byte[]> prepare, final int bodyLimit, final long deadline,
                        final ScheduledExecutorService timers, final Runnable abort)
            throws IOException, InterruptedException {
        if (deadline - System.nanoTime() <= 0) {
            return false;
        }
        throwIfInterrupted();
        final byte[] body = prepare.get();
        if (body.length == 0) {
            return false;
        }
        return writeWithWatchdog(body, bodyLimit, deadline, timers, abort);
    }

    private boolean writeWithWatchdog(final byte[] body, final int bodyLimit, final long deadline,
                                      final ScheduledExecutorService timers, final Runnable abort) throws IOException {
        final long writeBudget = Math.min(deadline - System.nanoTime(), WRITE_NANOS);
        if (writeBudget <= 0) {
            return false;
        }
        final AtomicBoolean writing = new AtomicBoolean(true);
        final ScheduledFuture<?> timeout;
        try {
            timeout = timers.schedule(() -> {
                if (writing.compareAndSet(true, false)) {
                    abort.run();
                }
            }, writeBudget, TimeUnit.NANOSECONDS);
        } catch (final RejectedExecutionException stopped) {
            return false;
        }
        try {
            return writeFrame(body, bodyLimit);
        } finally {
            writing.set(false);
            timeout.cancel(false);
        }
    }

    private boolean writeFrame(final byte[] body, final int bodyLimit) throws IOException {
        try {
            final boolean written = PeerFrames.write(output, body, bodyLimit);
            if (written) {
                output.flush();
            }
            return written;
        } catch (final IOException failure) {
            closeAfterFailure(failure);
            throw failure;
        }
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }

    private static void throwIfInterrupted() throws InterruptedException {
        // Clear the interrupt flag when reporting it as an exception.
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
    }

    private void closeAfterFailure(final Exception failure) {
        try {
            close();
        } catch (final IOException closing) {
            if (failure != closing) {
                failure.addSuppressed(closing);
            }
        }
    }
}
