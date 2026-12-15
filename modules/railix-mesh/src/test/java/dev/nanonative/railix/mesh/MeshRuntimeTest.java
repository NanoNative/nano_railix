package dev.nanonative.railix.mesh;

import dev.nanonative.railix.core.project.FlowContinuation;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static dev.nanonative.railix.mesh.OffloadResult.Incomplete.NOT_ADMITTED;
import static dev.nanonative.railix.mesh.OffloadResult.Incomplete.UNCERTAIN;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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
    void checksTheRemainingBudgetWhenClaimingARemoteFlowSlot() throws Exception {
        final var transport = new AtomicReference<Callbacks>();
        final var continuation = new FlowContinuation(FLOW, 0, RailixValue.object(Map.of()));
        try (MeshRuntime mesh = open(transport::set, ignored -> NOT_ADMITTED)) {
            mesh.start();
            final Callbacks callbacks = transport.get();
            final FutureTask<Optional<AdmittedFlow>> request;
            synchronized (mesh) {
                final long deadline = System.nanoTime() + MILLISECONDS.toNanos(500);
                request = new FutureTask<>(() -> callbacks.admit().tryAdmit(continuation, deadline));
                final Thread reader = Thread.ofVirtual().start(request);
                while (reader.getState() != Thread.State.BLOCKED && deadline - System.nanoTime() > 0) {
                    Thread.sleep(1);
                }
                assertEquals(Thread.State.BLOCKED, reader.getState());
                NANOSECONDS.sleep(deadline - System.nanoTime());
            }
            assertTrue(request.get(2, SECONDS).isEmpty());
            final long nearDeadline = System.nanoTime() + MILLISECONDS.toNanos(10);
            assertTrue(callbacks.admit().tryAdmit(continuation, nearDeadline).isEmpty());
            callbacks.admit().tryAdmit(continuation, System.nanoTime() + SECONDS.toNanos(1)).orElseThrow().close();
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
    void aRefusalInTheLastTenMillisecondsEndsPlacement() throws Exception {
        final List<PeerRef> attempted = new ArrayList<>();
        try (MeshRuntime mesh = open(MeshRuntimeTest::joinPlacementPeers, (continuation, deadline) -> peer -> {
            attempted.add(peer);
            assertDoesNotThrow(() -> NANOSECONDS.sleep(deadline - System.nanoTime() - MILLISECONDS.toNanos(8)));
            return NOT_ADMITTED;
        }, ignored -> {}, () -> {})) {
            mesh.start();
            assertInstanceOf(RunResult.Rejected.class, offload(mesh, ignored -> fail("Every attempt was refused.")));
            assertEquals(List.of(peer(4)), attempted);
        }
    }

    @Test
    void interruptionAfterTheLastPeerRefusesReturnsCancelled() throws Exception {
        try (var callers = Executors.newVirtualThreadPerTaskExecutor();
             MeshRuntime mesh = open(peers -> assertTrue(peers.peerUpdated().test(peer(1), ready(1))), target -> {
                 Thread.currentThread().interrupt();
                 return NOT_ADMITTED;
             })) {
            mesh.start();
            final Future<RunResult> call = callers.submit(() -> offload(mesh, ignored -> fail("Offload was refused")));
            assertInstanceOf(RunResult.Cancelled.class, call.get(2, SECONDS));
        }
    }

    @Test
    void routesToCWhileBIsBusyAndAfterBStartsDraining() throws Exception {
        final AtomicReference<Callbacks> membership = new AtomicReference<>();
        final PeerRef b = peer(1);
        final PeerRef c = peer(2);
        final var arrivals = new LinkedBlockingQueue<PeerRef>();
        final var replies = Map.of(b, new CompletableFuture<OffloadResult>(), c, new CompletableFuture<OffloadResult>());
        final var success = new OffloadResult.Completed(OUTCOME);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor();
             MeshRuntime mesh = open(membership::set, target -> {
                 arrivals.add(target);
                 return replies.get(target).join();
             })) {
            mesh.start();
            final Callbacks peers = membership.get();
            assertTrue(peers.peerUpdated().test(b, ready(1)));
            final Callable<RunResult> overflow = () -> placeWhileLocalSlotIsBusy(mesh, ignored -> {});
            final Future<RunResult> first = threads.submit(() -> offload(mesh, ignored -> {}));
            try {
                assertEquals(b, arrivals.poll(2, SECONDS));
                assertTrue(peers.peerUpdated().test(c, ready(1)));
                final Future<RunResult> second = threads.submit(overflow);
                assertEquals(c, arrivals.poll(2, SECONDS));

                assertTrue(peers.peerUpdated().test(b, new PeerStatus(INCARNATION, PeerStatus.Phase.DRAINING,
                        ENDPOINT, 1, 0, Optional.of(FLOW))));
                assertTrue(peers.peerUpdated().test(c, new PeerStatus(INCARNATION, PeerStatus.Phase.READY,
                        ENDPOINT, 1, 0, Optional.of(FLOW))));
                assertInstanceOf(RunResult.Rejected.class, threads.submit(overflow).get(2, SECONDS));
                replies.get(c).complete(success);
                assertEquals(OUTCOME, second.get(2, SECONDS));
                assertEquals(OUTCOME, threads.submit(overflow).get(2, SECONDS));
            } finally {
                replies.values().forEach(reply -> reply.complete(success));
            }
            assertEquals(OUTCOME, first.get(2, SECONDS));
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
        return open(start, (continuation, deadline) -> attempt, awaitReplies, close);
    }

    private static MeshRuntime open(final Consumer<Callbacks> start, final MeshTransport.PrepareOffload prepare,
                                    final MeshTransport.AwaitReplies awaitReplies, final Runnable close) throws Exception {
        final MeshStore store = new MeshStore(Path.of("identity.p12"), Path.of("identity.password"));
        final MeshConfig config = new MeshConfig(new UUID(0, 10), ENDPOINT, ENDPOINT, List.of(),
                1, store, store, Optional.of(FLOW));
        return new MeshRuntime(config, "test-build", ignored -> fail("Received an invocation."),
                (configured, build, callbacks) -> new MeshTransport(new UUID(0, 11),
                        () -> start.accept(callbacks), prepare, awaitReplies, close));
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
