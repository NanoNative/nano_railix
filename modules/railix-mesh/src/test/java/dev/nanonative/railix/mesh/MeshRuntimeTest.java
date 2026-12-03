package dev.nanonative.railix.mesh;

import dev.nanonative.railix.core.runtime.RunResult;
import dev.nanonative.railix.core.value.RailixValue;
import dev.nanonative.railix.mesh.MeshTransport.Callbacks;
import dev.nanonative.railix.mesh.MeshTransport.PeerRef;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static dev.nanonative.railix.mesh.OffloadResult.Incomplete.NOT_ADMITTED;
import static dev.nanonative.railix.mesh.OffloadResult.Incomplete.UNCERTAIN;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class MeshRuntimeTest {
    private static final String FLOW = "http";
    private static final RunResult OUTCOME = new RunResult.Succeeded(RailixValue.object(Map.of()));
    private static final PeerEndpoint ENDPOINT = new PeerEndpoint("127.0.0.1", 7400);
    private static final UUID INCARNATION = new UUID(0, 20);

    @Test
    void aDepartureOnlyRemovesTheMatchingJoin() throws Exception {
        final UUID replicaId = new UUID(0, 1);
        final PeerRef earlier = new PeerRef(replicaId, 1);
        final PeerRef current = new PeerRef(replicaId, 2);
        final AtomicReference<Callbacks> callbacks = new AtomicReference<>();
        final List<PeerRef> attempted = new ArrayList<>();
        try (MeshRuntime mesh = open(callbacks::set, peer -> {
            attempted.add(peer);
            return new OffloadResult.Completed(OUTCOME);
        })) {
            mesh.start();
            assertTrue(callbacks.get().peerUpdated().test(earlier, ready(1)));
            assertTrue(callbacks.get().peerUpdated().test(current, ready(1)));
            callbacks.get().peerLeft().accept(earlier);
            assertEquals(OUTCOME, offload(mesh, ignored -> {}));
            assertEquals(List.of(current), attempted);
            assertEquals(RailixValue.array(List.of(RailixValue.object(Map.of(
                    "replicaId", RailixValue.string(replicaId.toString()),
                    "incarnationId", RailixValue.string(INCARNATION.toString()),
                    "status", RailixValue.string("ready"),
                    "advertisedEndpoint", ENDPOINT.value(),
                    "flowCapacity", RailixValue.number(1),
                    "availableFlowSlots", RailixValue.number(1),
                    "offloadFlow", RailixValue.string(FLOW)
            )))), mesh.status().values().get("peers"));

            callbacks.get().peerLeft().accept(new PeerRef(replicaId, current.generation()));
            assertEquals(RailixValue.array(List.of()), mesh.status().values().get("peers"));
        }
    }

    @Test
    void placementStopsAfterPossibleAdmission() throws Exception {
        final List<PeerRef> attempted = new ArrayList<>();
        final List<Boolean> acknowledged = new ArrayList<>();
        try (MeshRuntime mesh = open(MeshRuntimeTest::joinPlacementPeers, target -> {
            attempted.add(target);
            return target.equals(peer(4)) ? NOT_ADMITTED : UNCERTAIN;
        })) {
            mesh.start();
            final RunResult.Failed result = assertInstanceOf(RunResult.Failed.class, offload(mesh, acknowledged::add));
            assertEquals(MeshErrors.FLOW_UNCERTAIN, result.failure().code());
            assertEquals(List.of(peer(4), peer(3)), attempted);
            assertEquals(List.of(false), acknowledged);
        }
    }

    @Test
    void placementCanReachTheFourthPeerAfterThreeRefusals() throws Exception {
        final List<PeerRef> attempted = new ArrayList<>();
        final List<Boolean> acknowledged = new ArrayList<>();
        try (MeshRuntime mesh = open(MeshRuntimeTest::joinPlacementPeers, target -> {
            attempted.add(target);
            return target.equals(peer(1)) ? new OffloadResult.Completed(OUTCOME) : NOT_ADMITTED;
        })) {
            mesh.start();
            assertEquals(OUTCOME, offload(mesh, acknowledged::add));
            assertEquals(List.of(peer(4), peer(3), peer(2), peer(1)), attempted);
            assertEquals(List.of(true), acknowledged);
        }
    }

    @Test
    void pendingOffloadsFollowMembershipEvenWhileAnEarlierCallIsWaiting() throws Exception {
        final AtomicReference<Callbacks> membership = new AtomicReference<>();
        final CompletableFuture<PeerRef> firstAttempt = new CompletableFuture<>();
        final CompletableFuture<OffloadResult> finishFirst = new CompletableFuture<>();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor();
             MeshRuntime mesh = open(membership::set, target -> {
                 if (firstAttempt.complete(target)) {
                     return finishFirst.join();
                 }
                 return new OffloadResult.Completed(OUTCOME);
             })) {
            mesh.start();
            final Callbacks peers = membership.get();
            assertTrue(peers.peerUpdated().test(peer(1), ready(1)));
            // This caller holds the local slot and waits for its first offload.
            final Future<RunResult> first = threads.submit(() -> offload(mesh, ignored -> {}));
            try {
                assertEquals(peer(1), firstAttempt.get(2, SECONDS));
                assertInstanceOf(RunResult.Rejected.class, placeWhileLocalSlotIsBusy(mesh, ignored -> {}));
                assertTrue(peers.peerUpdated().test(peer(2), ready(Integer.MAX_VALUE)));
                assertEquals(OUTCOME, placeWhileLocalSlotIsBusy(mesh, ignored -> {}));
                peers.peerLeft().accept(peer(1));
                assertTrue(peers.peerUpdated().test(peer(3), ready(1)));
                assertTrue(peers.peerUpdated().test(peer(2), new PeerStatus(INCARNATION, PeerStatus.Phase.DRAINING,
                        ENDPOINT, Integer.MAX_VALUE, 0, Optional.of(FLOW))));
                // Peer 3 is ready, but the earlier pending call still counts against its one slot.
                assertInstanceOf(RunResult.Rejected.class, placeWhileLocalSlotIsBusy(mesh, ignored -> {}));
            } finally {
                finishFirst.complete(new OffloadResult.Completed(OUTCOME));
            }
            assertEquals(OUTCOME, first.get(2, SECONDS));
            assertEquals(OUTCOME, offload(mesh, ignored -> {}));
        }
    }

    @Test
    void closeWaitsForTransportStartup() throws Exception {
        final CountDownLatch starting = new CountDownLatch(1);
        final CountDownLatch finishStartup = new CountDownLatch(1);
        final CountDownLatch closing = new CountDownLatch(1);
        final AtomicBoolean started = new AtomicBoolean();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor();
             MeshRuntime mesh = open(callbacks -> {
                 starting.countDown();
                 try {
                     assertTrue(finishStartup.await(5, SECONDS));
                     started.set(true);
                 } catch (final InterruptedException stopped) {
                     Thread.currentThread().interrupt();
                     fail(stopped);
                 }
             }, ignored -> NOT_ADMITTED, () -> assertTrue(started.get()))) {
            final Future<?> start = threads.submit(mesh::start);
            final Future<?> close;
            try {
                assertTrue(starting.await(5, SECONDS));
                close = threads.submit(() -> {
                    closing.countDown();
                    mesh.close();
                });
                assertTrue(closing.await(5, SECONDS));
                assertThrows(TimeoutException.class, () -> close.get(100, MILLISECONDS));
            } finally {
                finishStartup.countDown();
            }
            start.get(5, SECONDS);
            close.get(5, SECONDS);
        }
    }

    @Test
    void closesBeforeStartupWithoutDrainingReplies() throws Exception {
        final AtomicBoolean closed = new AtomicBoolean();
        try (MeshRuntime mesh = open(callbacks -> fail("Started during shutdown."), ignored -> NOT_ADMITTED,
                deadline -> fail("Waited for replies before startup."), () -> closed.set(true))) {
            mesh.drain();
            mesh.close();
            assertTrue(closed.get());
        }
    }

    @Test
    void closesTransportAndPreservesDrainFailure() throws Exception {
        final var drainFailure = new IllegalStateException("Reply drain failed.");
        final var closeFailure = new IllegalStateException("Transport cleanup failed.");
        try (MeshRuntime mesh = open(callbacks -> {}, ignored -> NOT_ADMITTED,
                deadline -> { throw drainFailure; }, () -> { throw closeFailure; })) {
            mesh.start();
            mesh.drain();
            final IllegalStateException failure = assertThrows(IllegalStateException.class, mesh::close);
            assertSame(drainFailure, failure);
            assertEquals(List.of(closeFailure), List.of(failure.getSuppressed()));
        }
    }

    private static MeshRuntime open(final Consumer<Callbacks> start, final Function<PeerRef, OffloadResult> attempt)
            throws Exception {
        return open(start, attempt, () -> {});
    }

    private static MeshRuntime open(final Consumer<Callbacks> start, final Function<PeerRef, OffloadResult> attempt,
                                    final Runnable close) throws Exception {
        return open(start, attempt, ignored -> {}, close);
    }

    private static MeshRuntime open(final Consumer<Callbacks> start, final Function<PeerRef, OffloadResult> attempt,
                                    final MeshTransport.AwaitReplies awaitReplies, final Runnable close) throws Exception {
        final MeshStore store = new MeshStore(Path.of("identity.p12"), Path.of("identity.password"));
        final MeshConfig config = new MeshConfig(new UUID(0, 10), ENDPOINT, ENDPOINT, List.of(),
                1, store, store, Optional.of(FLOW));
        return new MeshRuntime(config, "test-build", ignored -> fail("Received an invocation."),
                (configured, build, callbacks) -> new MeshTransport(new UUID(0, 11),
                        () -> start.accept(callbacks), (continuation, deadline) -> attempt,
                        awaitReplies, close));
    }

    private static RunResult offload(final MeshRuntime mesh, final Consumer<Boolean> acknowledged) {
        return mesh.place(FLOW, 0, () -> RailixValue.object(Map.of()),
                () -> placeWhileLocalSlotIsBusy(mesh, acknowledged),
                ignored -> fail("Offloaded while the local slot was free."));
    }

    private static RunResult placeWhileLocalSlotIsBusy(final MeshRuntime mesh, final Consumer<Boolean> acknowledged) {
        return mesh.place(FLOW, 0, () -> RailixValue.object(Map.of()),
                () -> fail("Ran locally while the only slot was reserved."), acknowledged);
    }

    private static void joinPlacementPeers(final Callbacks callbacks) {
        // Join order differs from both UUID order and descending capacity.
        for (final int replica : List.of(2, 4, 1, 3)) {
            assertTrue(callbacks.peerUpdated().test(peer(replica), ready(replica)));
        }
        final PeerStatus membershipOnly = new PeerStatus(INCARNATION, PeerStatus.Phase.READY, ENDPOINT, 5, 5, Optional.empty());
        assertTrue(callbacks.peerUpdated().test(peer(5), membershipOnly));
    }

    private static PeerRef peer(final int replica) {
        return new PeerRef(new UUID(0, replica), 1);
    }

    private static PeerStatus ready(final int slots) {
        return new PeerStatus(INCARNATION, PeerStatus.Phase.READY, ENDPOINT, slots, slots, Optional.of(FLOW));
    }
}
