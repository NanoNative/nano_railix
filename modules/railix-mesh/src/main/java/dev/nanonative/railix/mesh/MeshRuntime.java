package dev.nanonative.railix.mesh;

import dev.nanonative.railix.core.project.FlowContinuation;
import dev.nanonative.railix.core.project.WorkflowRuntime;
import dev.nanonative.railix.core.runtime.RunFailure;
import dev.nanonative.railix.core.runtime.RunResult;
import dev.nanonative.railix.core.value.RailixValue;
import dev.nanonative.railix.mesh.MeshTransport.PeerRef;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static dev.nanonative.railix.mesh.OffloadResult.Incomplete.NOT_ADMITTED;

/** Owns mesh membership, admission and Flow placement for a generated application. */
public final class MeshRuntime implements AutoCloseable {
    private static final long INVOCATION_NANOS = Duration.ofSeconds(5).toNanos();
    private static final long DRAIN_NANOS = Duration.ofSeconds(30).toNanos();
    private static final RailixValue ABSENT = RailixValue.nullValue();
    private static final RunResult CANCELLED = new RunResult.Cancelled();
    private static final RunResult UNCERTAIN = new RunResult.Failed(new RunFailure(
            MeshErrors.FLOW_UNCERTAIN, "The peer may have admitted the Flow. Its outcome is unavailable.", ""));

    private final MeshConfig config;
    private final MeshTransport transport;
    // Transport callbacks can acquire the membership monitor while starting or stopping.
    private final Object transportLifecycle = new Object();
    private final UUID replicaId;
    private final String build;
    private final Map<UUID, Member> members = new TreeMap<>();
    private List<PeerRef> offloadPeers = List.of();
    private final Function<FlowContinuation, Optional<RunResult>> runContinuation;
    private volatile RailixValue.ObjectValue status;
    private volatile ReplicaAvailability advertisement;
    private RailixValue lastRejection = ABSENT;
    private int available;
    private boolean started; // Guarded by transportLifecycle.
    private boolean closed; // Written under both the state and lifecycle monitors.
    private boolean draining;
    private long drainDeadline;

    MeshRuntime(final MeshConfig config, final String build,
                final Function<FlowContinuation, Optional<RunResult>> runContinuation,
                final MeshTransport.Open openTransport)
            throws IOException, GeneralSecurityException, InterruptedException {
        this.config = config;
        this.build = build;
        this.runContinuation = runContinuation;
        available = config.flowCapacity();
        final MeshTransport.Callbacks callbacks = new MeshTransport.Callbacks(this::localAdvertisement, this::admitRemote,
                () -> acceptingPeers(this), (peer, status) -> updatePeer(this, peer, status),
                peer -> removePeer(this, peer), reason -> rejectPeer(this, reason));
        transport = openTransport.apply(config, build, callbacks);
        replicaId = transport.replicaId();
        publish("starting");
    }

    /**
     * Opens a mesh replica with the generated application's continuation entrypoint.
     * @param configurationPath startup path or Java null to keep mesh inactive
     * @param logicalBuildId identity embedded by the production build
     * @param knownTrigger checks the configured Flow against the compiled application
     * @param runContinuation runs the compiled continuation or returns empty before execution if declined
     * @return the mesh owner, or empty when mesh is inactive
     * @throws IOException for unusable configuration, credentials or listener
     */
    public static Optional<MeshRuntime> open(final String configurationPath, final String logicalBuildId,
            final Predicate<String> knownTrigger, final Function<FlowContinuation, Optional<RunResult>> runContinuation) throws IOException {
        if (configurationPath == null) {
            return Optional.empty();
        }
        if (configurationPath.isBlank()) {
            throw new IOException(MeshErrors.STARTUP_FAILED_PREFIX + MeshErrors.CONFIG_PATH_REQUIRED);
        }
        try {
            return Optional.of(openConfigured(Path.of(configurationPath), logicalBuildId, knownTrigger, runContinuation));
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(MeshErrors.STARTUP_FAILED_PREFIX + MeshErrors.LISTEN_LOOKUP_INTERRUPTED, interrupted);
        } catch (final IOException | GeneralSecurityException | IllegalArgumentException failure) {
            throw new IOException(MeshErrors.STARTUP_FAILED_PREFIX + failure.getMessage(), failure);
        }
    }

    private static MeshRuntime openConfigured(final Path configurationPath, final String logicalBuildId,
            final Predicate<String> knownTrigger, final Function<FlowContinuation, Optional<RunResult>> runContinuation)
            throws IOException, GeneralSecurityException, InterruptedException {
        final MeshConfig config = MeshConfig.load(configurationPath);
        if (config.offloadFlow().filter(knownTrigger.negate()).isPresent()) {
            throw new IOException(MeshErrors.INVALID_OFFLOAD_FLOW);
        }
        return new MeshRuntime(config, logicalBuildId, runContinuation, TlsMeshTransport::open);
    }

    /** Starts peer processing after the application's local sources launch successfully. */
    public void start() {
        synchronized (transportLifecycle) {
            synchronized (this) {
                if (closed || draining || started) {
                    return;
                }
                publish("waiting");
            }
            transport.start().run();
            started = true;
        }
    }

    /** @return the immutable current view for authenticated local observation */
    public RailixValue.ObjectValue status() {
        return status;
    }

    /** @return whether the startup configuration enables Flow offloading */
    public boolean offloadEnabled() {
        return config.offloadFlow().isPresent();
    }

    /** @return the Flow selected for offloading, or empty for membership-only operation */
    public Optional<String> offloadFlow() {
        return config.offloadFlow();
    }

    /** Selects local admission or places the selected Flow at one connected replica. */
    public RunResult place(final String trigger, final int outcome, final Supplier<RailixValue.ObjectValue> input,
                           final Supplier<RunResult> local, final Consumer<Boolean> recordOffload) {
        if (!offloadEnabled()) {
            return local.get();
        }
        // The pilot allows every Flow locally. Only the configured Flow can cross a peer connection.
        if (reserveLocalFlow()) {
            try {
                return local.get();
            } finally {
                releaseFlow();
            }
        }
        final long deadline = System.nanoTime() + INVOCATION_NANOS;
        final OffloadResult result = tryOffload(trigger, () -> new FlowContinuation(trigger, outcome, input.get()), deadline);
        return switch (result) {
            case OffloadResult.Completed completed -> {
                recordOffload.accept(true);
                yield completed.result();
            }
            case OffloadResult.Incomplete.NOT_ADMITTED -> WorkflowRuntime.sourceUnavailable(trigger);
            case OffloadResult.Incomplete.CANCELLED -> CANCELLED;
            case OffloadResult.Incomplete.UNCERTAIN -> {
                recordOffload.accept(false);
                yield UNCERTAIN;
            }
        };
    }

    private OffloadResult tryOffload(final String trigger, final Supplier<FlowContinuation> continuation, final long deadline) {
        final Iterator<PeerRef> candidates;
        Member reservedPeer;
        synchronized (this) {
            if (draining || closed || !isOffloadFlow(trigger)) {
                return NOT_ADMITTED;
            }
            candidates = offloadPeers.iterator();
            final Optional<Member> first = reserveNextPeer(candidates, deadline);
            if (first.isEmpty()) {
                return NOT_ADMITTED;
            }
            reservedPeer = first.orElseThrow();
        }
        try {
            final var attempt = transport.prepareOffload().apply(continuation, deadline);
            while (deadline - System.nanoTime() > FlowAdmission.MARGIN_NANOS) {
                final OffloadResult result = attempt.apply(reservedPeer.peer);
                if (result != NOT_ADMITTED) {
                    return result;
                }
                // Keep the prepared invocation covered by a reservation when retrying on another peer.
                synchronized (this) {
                    if (Thread.currentThread().isInterrupted()) {
                        return OffloadResult.Incomplete.CANCELLED;
                    }
                    final Optional<Member> next = reserveNextPeer(candidates, deadline);
                    if (next.isEmpty()) {
                        return NOT_ADMITTED;
                    }
                    reservedPeer.pendingOffloads--;
                    reservedPeer = next.orElseThrow();
                }
            }
            return NOT_ADMITTED;
        } finally {
            synchronized (this) {
                reservedPeer.pendingOffloads--;
            }
        }
    }

    // Called under the membership monitor. A snapshot candidate may have drained or rejoined since it was ranked.
    private Optional<Member> reserveNextPeer(final Iterator<PeerRef> candidates, final long deadline) {
        if (deadline - System.nanoTime() <= FlowAdmission.MARGIN_NANOS) {
            return Optional.empty();
        }
        while (candidates.hasNext()) {
            final PeerRef peer = candidates.next();
            final Member member = members.get(peer.replicaId());
            if (member != null && member.peer.equals(peer) && eligibleForOffload(member)
                    && member.pendingOffloads < member.status.flowCapacity()) {
                member.pendingOffloads++;
                return Optional.of(member);
            }
        }
        return Optional.empty();
    }

    private boolean eligibleForOffload(final Member member) {
        return member.status.phase() == PeerStatus.Phase.READY
                && member.status.offloadFlow().filter(this::isOffloadFlow).isPresent();
    }

    private boolean isOffloadFlow(final String trigger) {
        final Optional<String> configured = config.offloadFlow();
        return configured.isPresent() && trigger.equals(configured.orElseThrow());
    }

    private synchronized Optional<AdmittedFlow> admitRemote(final FlowContinuation continuation, final long deadline) {
        if (!isOffloadFlow(continuation.trigger()) || deadline - System.nanoTime() <= FlowAdmission.MARGIN_NANOS || !reserveFlow()) {
            return Optional.empty();
        }
        return Optional.of(new AdmittedFlow(() -> runContinuation.apply(continuation), this::releaseFlow));
    }

    private synchronized boolean reserveLocalFlow() {
        return reserveFlow();
    }

    // Both admission paths hold the runtime monitor while claiming a slot.
    private boolean reserveFlow() {
        if (draining || closed || available == 0) {
            return false;
        }
        available--;
        advertisement = null;
        return true;
    }

    private synchronized void releaseFlow() {
        available++;
        if (!draining && !closed) {
            advertisement = null;
        }
        if (draining) {
            notifyAll();
        }
    }

    /** Stops new admission while allowing admitted work to return outcomes. */
    public synchronized void drain() {
        if (closed || draining) {
            return;
        }
        draining = true;
        drainDeadline = System.nanoTime() + DRAIN_NANOS;
        advertisement = null;
        publish("draining");
    }

    private ReplicaAvailability localAdvertisement() {
        final ReplicaAvailability cached = advertisement;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (advertisement == null) {
                advertisement = draining ? new ReplicaAvailability(PeerStatus.Phase.DRAINING, 0)
                        : new ReplicaAvailability(PeerStatus.Phase.READY, available);
            }
            return advertisement;
        }
    }

    /** Waits for drain when requested and closes the peer transport. */
    @Override
    public void close() {
        synchronized (transportLifecycle) {
            if (closed) {
                return;
            }
            try (transport) {
                try {
                    awaitDrain();
                } catch (final InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } finally {
                    synchronized (this) {
                        closed = true;
                        members.clear();
                        publishMembership("draining");
                    }
                }
            }
        }
    }

    private void awaitDrain() throws InterruptedException {
        final long deadline;
        synchronized (this) {
            if (!draining) {
                return;
            }
            while (available < config.flowCapacity()) {
                final long remaining = drainDeadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
            deadline = drainDeadline;
        }
        if (started) {
            transport.awaitReplies().accept(deadline);
        }
    }

    private void publishMembership(final String phase) {
        offloadPeers = members.values().stream()
                .filter(this::eligibleForOffload)
                .sorted(Comparator.comparingInt((Member member) -> member.status.availableFlowSlots()).reversed())
                .map(member -> member.peer)
                .toList();
        publish(phase);
    }

    private void publish(final String phase) {
        final List<RailixValue> observed = members.values().stream().<RailixValue>map(member -> member.observation).toList();
        status = RailixValue.object(Map.of(
                "status", RailixValue.string(draining ? "draining" : phase),
                "logicalBuildId", RailixValue.string(build),
                "replicaId", RailixValue.string(replicaId.toString()),
                "peers", RailixValue.array(observed),
                "rejection", lastRejection
        ));
    }

    // One membership entry per join. The MeshRuntime monitor guards its status and pending calls.
    private static final class Member {
        private final PeerRef peer;
        private PeerStatus status;
        private RailixValue.ObjectValue observation;
        private int pendingOffloads;

        private Member(final PeerRef peer, final PeerStatus status) {
            this.peer = peer;
            updateStatus(status);
        }

        private void updateStatus(final PeerStatus status) {
            this.status = status;
            observation = observePeer(peer, status);
        }
    }

    private static RailixValue.ObjectValue observePeer(final PeerRef peer, final PeerStatus status) {
        return RailixValue.object(Map.of(
                "replicaId", RailixValue.string(peer.replicaId().toString()),
                "incarnationId", RailixValue.string(status.incarnationId().toString()),
                "status", RailixValue.string(status.phase().label()),
                "advertisedEndpoint", status.advertisedEndpoint().value(),
                "flowCapacity", RailixValue.number(status.flowCapacity()),
                "availableFlowSlots", RailixValue.number(status.availableFlowSlots()),
                "offloadFlow", status.offloadFlow().<RailixValue>map(RailixValue::string).orElse(ABSENT)
        ));
    }

    private static boolean acceptingPeers(final MeshRuntime mesh) {
        synchronized (mesh) {
            return !mesh.closed && !mesh.draining;
        }
    }

    private static boolean updatePeer(final MeshRuntime mesh, final PeerRef peer, final PeerStatus status) {
        synchronized (mesh) {
            if (mesh.closed) {
                return false;
            }
            final Member member = mesh.members.get(peer.replicaId());
            if (member != null && member.peer.equals(peer)) {
                member.updateStatus(status);
            } else {
                mesh.members.put(peer.replicaId(), new Member(peer, status));
            }
            mesh.publishMembership("joined");
            return true;
        }
    }

    private static void removePeer(final MeshRuntime mesh, final PeerRef peer) {
        synchronized (mesh) {
            final Member member = mesh.members.get(peer.replicaId());
            if (member != null && member.peer.equals(peer)) {
                mesh.members.remove(peer.replicaId());
                mesh.publishMembership(mesh.members.isEmpty() ? "waiting" : "joined");
            }
        }
    }

    private static void rejectPeer(final MeshRuntime mesh, final String reason) {
        synchronized (mesh) {
            if (!mesh.closed) {
                mesh.lastRejection = RailixValue.string(reason);
                mesh.publish(mesh.members.isEmpty() ? "rejected" : "joined");
            }
        }
    }
}
