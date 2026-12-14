package dev.nanonative.railix.mesh;

import dev.nanonative.railix.core.project.FlowContinuation;
import dev.nanonative.railix.mesh.MeshTransport.Callbacks;
import dev.nanonative.railix.mesh.MeshTransport.PeerRef;
import dev.nanonative.railix.mesh.peer.PeerConnection;
import dev.nanonative.railix.mesh.peer.PeerFlowCalls;
import dev.nanonative.railix.mesh.peer.PeerSession;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static dev.nanonative.railix.mesh.OffloadResult.Incomplete.CANCELLED;
import static dev.nanonative.railix.mesh.OffloadResult.Incomplete.NOT_ADMITTED;

/** Owns the listener, dial attempts and retained connections for the framed TLS protocol. */
final class TlsMeshTransport {
    private static final long LISTEN_LOOKUP_NANOS = Duration.ofSeconds(5).toNanos();
    private static final long JOIN_NANOS = Duration.ofSeconds(5).toNanos();
    // Leave room in the 16 KiB observation response for multibyte hostnames and status metadata.
    private static final int MAX_CONNECTED_PEERS = 12;

    private TlsMeshTransport() {}

    static MeshTransport open(final MeshConfig config, final String build, final Callbacks callbacks)
            throws IOException, GeneralSecurityException, InterruptedException {
        return open(config, build, callbacks, new ServerSocket());
    }

    static MeshTransport open(final MeshConfig config, final String build, final Callbacks callbacks,
                              final ServerSocket listener) throws IOException, GeneralSecurityException, InterruptedException {
        final PeerAddressResolver resolver = new PeerAddressResolver();
        try {
            final State state = new State(config, build, listener, resolver, callbacks);
            try {
                final InetSocketAddress listen = resolver.resolve(config.listen(), System.nanoTime() + LISTEN_LOOKUP_NANOS)
                        .getFirst();
                listener.setReuseAddress(true);
                listener.bind(listen, 1);
                return new MeshTransport(state.peerSession.replicaId(), () -> start(state),
                        (continuation, deadline) -> prepareOffload(state, continuation, deadline),
                        deadline -> awaitReplies(state, deadline), () -> close(state));
            } catch (final IOException | InterruptedException | RuntimeException failure) {
                state.peerSession.close();
                state.connections.shutdownNow();
                throw failure;
            }
        } catch (final IOException | GeneralSecurityException | InterruptedException | RuntimeException failure) {
            try {
                listener.close();
            } catch (final IOException closing) {
                failure.addSuppressed(closing);
            }
            throw failure;
        }
    }

    private static void start(final State state) {
        synchronized (state) {
            if (state.closed || !state.callbacks.acceptingPeers().getAsBoolean()
                    || state.acceptor.getState() != Thread.State.NEW) {
                return;
            }
            state.acceptor.start();
            for (final PeerEndpoint seed : state.config.bootstrap()) {
                state.connections.execute(() -> dial(state, seed));
            }
        }
    }

    private static Function<PeerRef, OffloadResult> prepareOffload(final State state,
            final Supplier<FlowContinuation> continuation, final long deadline) {
        final Function<PeerFlowCalls, OffloadResult> attempt = PeerFlowCalls.prepare(continuation, deadline);
        return peer -> joinedConnection(state, peer).map(PeerConnection::flows).map(attempt)
                .orElseGet(() -> Thread.currentThread().isInterrupted() ? CANCELLED : NOT_ADMITTED);
    }

    private static Optional<PeerConnection> joinedConnection(final State state, final PeerRef peer) {
        synchronized (state) {
            final ConnectionAttempt joined = state.peers.get(peer.replicaId());
            if (joined != null && joined.peer.equals(peer)) {
                return Optional.of(joined.connection);
            }
            return Optional.empty();
        }
    }

    private static void awaitReplies(final State state, final long deadline) throws InterruptedException {
        final List<PeerConnection> drainingPeers;
        synchronized (state) {
            drainingPeers = connections(state);
        }
        for (final PeerConnection peer : drainingPeers) {
            if (!peer.closeAfterReplies(deadline)) {
                return;
            }
        }
    }

    private static void close(final State state) {
        final List<PeerConnection> closing;
        synchronized (state) {
            if (state.closed) {
                return;
            }
            state.closed = true;
            closing = connections(state);
            state.peers.clear();
            state.reservations.clear();
            state.notifyAll();
        }
        state.acceptor.interrupt();
        state.connections.shutdownNow();
        closing.forEach(PeerConnection::close);
        state.peerSession.close();
        try {
            state.listener.close();
        } catch (final IOException ignored) {
            // The acceptor has already been interrupted.
        }
    }

    private static List<PeerConnection> connections(final State state) {
        return Stream.concat(state.peers.values().stream(), state.reservations.values().stream())
                .map(attempt -> attempt.connection)
                .toList();
    }

    private static void accept(final State state) {
        try {
            while (!state.closed) {
                final Socket transport;
                try {
                    transport = state.listener.accept();
                } catch (final IOException failure) {
                    if (state.closed) {
                        return;
                    }
                    state.callbacks.rejected().accept(MeshErrors.LISTENER_UNAVAILABLE);
                    if (state.listener.isClosed()) {
                        return;
                    }
                    TimeUnit.SECONDS.sleep(1);
                    continue;
                }
                if (!accept(state, transport, System.nanoTime() + JOIN_NANOS)) {
                    try {
                        transport.close();
                    } catch (final IOException ignored) {
                        // Failure to close a rejected socket does not affect the listener.
                    }
                }
            }
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean accept(final State state, final Socket transport, final long deadline) {
        synchronized (state) {
            if (state.closed || !state.inboundJoin.tryAcquire()) {
                return false;
            }
            state.connections.execute(() -> {
                final ConnectionAttempt attempt = new ConnectionAttempt(state.inboundJoin);
                try {
                    attempt.heartbeatReceived = state.peerSession.accept(
                            transport, deadline, connection -> identify(attempt, connection),
                            () -> reserve(state, attempt), advertised -> update(state, attempt, advertised),
                            state.callbacks.rejected());
                } catch (final InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } finally {
                    finishAttempt(state, attempt);
                }
            });
            return true;
        }
    }

    private static void dial(final State state, final PeerEndpoint seed) {
        final BootstrapRetries.Backoff lookupBackoff = new BootstrapRetries.Backoff();
        List<BootstrapRetries.Target> targets = List.of();
        try {
            while (!state.closed) {
                final long deadline = System.nanoTime() + JOIN_NANOS;
                final List<InetSocketAddress> addresses = resolveSeed(state, seed, deadline);
                if (addresses.isEmpty()) {
                    Thread.sleep(lookupBackoff.nextDelayMillis());
                    continue;
                }
                lookupBackoff.reset();
                targets = state.bootstrap.replace(targets, addresses);
                connect(state, targets, deadline);
                if (!state.closed) {
                    state.bootstrap.awaitRetry(targets);
                }
            }
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            state.bootstrap.replace(targets, List.of());
        }
    }

    private static List<InetSocketAddress> resolveSeed(final State state, final PeerEndpoint seed, final long deadline)
            throws InterruptedException {
        try {
            return state.resolver.resolve(seed, deadline);
        } catch (final SocketTimeoutException expired) {
            rejectWhileIdle(state, MeshErrors.JOIN_TIMEOUT);
        } catch (final IOException failure) {
            rejectWhileIdle(state, MeshErrors.PEER_UNAVAILABLE);
        }
        return List.of();
    }

    private static void connect(final State state, final List<BootstrapRetries.Target> targets, final long deadline)
            throws InterruptedException {
        for (int index = 0; index < targets.size() && !state.closed; index++) {
            final BootstrapRetries.Target target = targets.get(index);
            final int addressesLeft = targets.size() - index;
            if (tryAddress(state, target, deadline, addressesLeft)) {
                return;
            }
        }
    }

    /** @return whether the dial outcome or join deadline ends this address scan */
    private static boolean tryAddress(final State state, final BootstrapRetries.Target target,
                                      final long deadline, final int addressesLeft) throws InterruptedException {
        if (!state.bootstrap.tryStart(target)) {
            return false;
        }
        try {
            final long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || !state.outboundJoin.tryAcquire(remaining, TimeUnit.NANOSECONDS)) {
                rejectWhileIdle(state, MeshErrors.JOIN_TIMEOUT);
                return true;
            }
            final ConnectionAttempt attempt = new ConnectionAttempt(state.outboundJoin);
            ConnectionAttempt retained;
            try {
                // The winning socket can join during the losing dial's backoff.
                retained = retainedConnection(state, target.replicaId());
                if (retained == null) {
                    // Leave time for the other addresses and carry unused time forward.
                    final long started = System.nanoTime();
                    final long budget = deadline - started;
                    if (budget <= 0) {
                        rejectWhileIdle(state, MeshErrors.JOIN_TIMEOUT);
                        return true;
                    }
                    final long attemptDeadline = started + Math.max(1, budget / addressesLeft);
                    attempt.heartbeatReceived = state.peerSession.dial(target.address(), attemptDeadline, connection -> {
                        identify(attempt, connection);
                        state.bootstrap.identify(target, connection.replicaId());
                    }, () -> reserve(state, attempt), advertised -> update(state, attempt, advertised),
                            state.callbacks.rejected());
                }
            } finally {
                finishAttempt(state, attempt);
            }
            if (attempt.connection != null) {
                retained = retainedConnection(state, attempt.connection.replicaId());
            }
            if (retained == null) {
                return attempt.heartbeatReceived;
            }
            final boolean retainedJoined = awaitDisconnection(state, retained);
            return retainedJoined || attempt.heartbeatReceived;
        } finally {
            state.bootstrap.finish(target);
        }
    }

    private static ConnectionAttempt retainedConnection(final State state, final UUID replica) {
        synchronized (state) {
            return replica == null ? null : connectionFor(state, replica);
        }
    }

    /** Waits until the replica disconnects and returns whether the retained connection joined. */
    private static boolean awaitDisconnection(final State state, final ConnectionAttempt retained)
            throws InterruptedException {
        synchronized (state) {
            final UUID replica = retained.connection.replicaId();
            while (!state.closed && connectionFor(state, replica) != null) {
                state.wait();
            }
            return !state.closed && retained.joined;
        }
    }

    private static ConnectionAttempt connectionFor(final State state, final UUID replica) {
        return state.peers.getOrDefault(replica, state.reservations.get(replica));
    }

    private static void rejectWhileIdle(final State state, final String reason) {
        synchronized (state) {
            if (state.peers.isEmpty()) {
                state.callbacks.rejected().accept(reason);
            }
        }
    }

    private static void identify(final ConnectionAttempt attempt, final PeerConnection connection) {
        // A losing dial still needs the peer ID to wait for the retained connection.
        attempt.connection = connection;
    }

    private static boolean reserve(final State state, final ConnectionAttempt attempt) {
        synchronized (state) {
            if (state.closed || !state.callbacks.acceptingPeers().getAsBoolean()) {
                return false;
            }
            final UUID replica = attempt.connection.replicaId();
            final ConnectionAttempt current = connectionFor(state, replica);
            if (current != null) {
                if (!attempt.connection.incarnationId().equals(current.connection.incarnationId())) {
                    state.callbacks.rejected().accept(MeshErrors.REPLICA_ALREADY_CONNECTED);
                }
                return false;
            }
            if (state.peers.size() + state.reservations.size() >= MAX_CONNECTED_PEERS) {
                state.callbacks.rejected().accept(MeshErrors.PEER_LIMIT_REACHED);
                return false;
            }
            attempt.peer = new PeerRef(replica, ++state.joinGeneration);
            state.reservations.put(replica, attempt);
            return true;
        }
    }

    private static boolean update(final State state, final ConnectionAttempt attempt,
                                  final PeerStatus advertised) {
        synchronized (state) {
            if (state.closed) {
                return false;
            }
            if (!attempt.joined) {
                final UUID replica = attempt.connection.replicaId();
                state.reservations.remove(replica, attempt);
                state.peers.put(replica, attempt);
                attempt.joined = true;
                attempt.permit.release();
            }
            return state.callbacks.peerUpdated().test(attempt.peer, advertised);
        }
    }

    private static void finishAttempt(final State state, final ConnectionAttempt attempt) {
        synchronized (state) {
            if (!attempt.joined) {
                attempt.permit.release();
                if (attempt.connection != null && state.reservations.remove(attempt.connection.replicaId(), attempt)) {
                    state.notifyAll();
                }
                return;
            }
            if (state.peers.remove(attempt.connection.replicaId(), attempt)) {
                if (attempt.heartbeatReceived) {
                    state.bootstrap.healthySessionEnded(attempt.connection.replicaId());
                }
                state.callbacks.peerLeft().accept(attempt.peer);
                state.notifyAll();
            }
        }
    }

    private static final class ConnectionAttempt {
        private final Semaphore permit;
        private PeerConnection connection;
        private PeerRef peer;
        private boolean joined;
        private boolean heartbeatReceived;

        private ConnectionAttempt(final Semaphore permit) {
            this.permit = permit;
        }
    }

    private static final class State {
        private final MeshConfig config;
        private final Callbacks callbacks;
        private final PeerSession peerSession;
        private final Semaphore inboundJoin = new Semaphore(1);
        private final Semaphore outboundJoin = new Semaphore(1, true);
        private final BootstrapRetries bootstrap = new BootstrapRetries();
        private final Map<UUID, ConnectionAttempt> peers = new TreeMap<>();
        private final Map<UUID, ConnectionAttempt> reservations = new HashMap<>();
        private final ExecutorService connections = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("railix-mesh-connection-", 0).factory());
        private final PeerAddressResolver resolver;
        private final ServerSocket listener;
        private final Thread acceptor;
        private volatile boolean closed;
        private long joinGeneration;

        private State(final MeshConfig config, final String build, final ServerSocket listener,
                      final PeerAddressResolver resolver, final Callbacks callbacks)
                throws IOException, GeneralSecurityException {
            this.config = config;
            this.listener = listener;
            this.resolver = resolver;
            this.callbacks = callbacks;
            peerSession = PeerSession.open(config.meshId(), build, config.advertised(), config.flowCapacity(),
                    config.offloadFlow(), config.identity().path(), config.identity().passwordFile(),
                    config.trust().path(), config.trust().passwordFile(), callbacks.advertise(), callbacks.admit());
            acceptor = Thread.ofVirtual().name("railix-mesh-listener").unstarted(() -> accept(this));
        }
    }
}
