package dev.nanonative.railix.mesh;

import dev.nanonative.railix.core.project.FlowContinuation;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Operations bound to one replica. MeshRuntime serializes startup, reply draining and shutdown. */
record MeshTransport(UUID replicaId, Runnable start, PrepareOffload prepareOffload,
                     AwaitReplies awaitReplies, Runnable shutdown) implements AutoCloseable {
    /** Releases resources acquired by open, including when startup never completed. */
    @Override
    public void close() {
        shutdown.run();
    }

    @FunctionalInterface
    interface Open {
        /** Prepares a transport whose peer callbacks begin at start. Start schedules processing and returns promptly. */
        MeshTransport apply(MeshConfig config, String build, Callbacks callbacks)
                throws IOException, GeneralSecurityException, InterruptedException;
    }

    @FunctionalInterface
    interface PrepareOffload {
        /** Prepares an invocation that tries one peer per call within the supplied ingress deadline. */
        Function<PeerRef, OffloadResult> apply(Supplier<FlowContinuation> continuation, long deadline);
    }

    @FunctionalInterface
    interface AwaitReplies {
        void accept(long deadline) throws InterruptedException;
    }

    /** Identifies one join within this transport. Assign a fresh generation on each join. */
    record PeerRef(UUID replicaId, long generation) {}

    record Advertisement(boolean draining, int availableFlowSlots) {}

    /** The transport publishes validated status for its active joins. An update returns whether it was accepted. */
    record Callbacks(Supplier<Advertisement> advertise, Function<FlowContinuation, Optional<AdmittedFlow>> admit,
                     BooleanSupplier acceptingPeers, BiPredicate<PeerRef, PeerStatus> peerUpdated,
                     Consumer<PeerRef> peerLeft, Consumer<String> rejected) {}
}
