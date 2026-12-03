package dev.nanonative.railix.mesh.peer;

import dev.nanonative.railix.core.project.FlowContinuation;
import dev.nanonative.railix.core.runtime.RunResult;
import dev.nanonative.railix.core.value.RailixJson;
import dev.nanonative.railix.core.value.RailixValue;
import dev.nanonative.railix.mesh.AdmittedFlow;
import dev.nanonative.railix.mesh.MeshErrors;
import dev.nanonative.railix.mesh.MeshUtil;
import dev.nanonative.railix.mesh.OffloadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PeerChannelTest {
    private static final String BUILD = "test-build";

    @Test
    void acceptsOnlyCanonicalInvocationIds() {
        assertTrue(MeshUtil.isCanonicalUuid("01234567-89ab-cdef-0123-456789abcdef"));
        for (final String invalid : List.of(
                "01234567-89ab-cdef-0123-456789abcde",
                "01234567-89ab-cdef-0123-456789ABCDEF",
                "01234567_89ab-cdef-0123-456789abcdef",
                "01234567-89ab-cdef-0123-456789abcdeg")) {
            assertFalse(MeshUtil.isCanonicalUuid(invalid), invalid);
        }
    }

    @Test
    void acceptsOnlyFixedWidthAdmissionBudgetsInRange() {
        assertEquals(0L, FlowWire.admissionNanos(RailixValue.string("0000000000")));
        assertEquals(5_000_000_000L, FlowWire.admissionNanos(RailixValue.string("5000000000")));
        for (final String invalid : List.of("123456789", "00000000000", "+000000000", "000000000\u0661", "5000000001")) {
            assertEquals(-1L, FlowWire.admissionNanos(RailixValue.string(invalid)), invalid);
        }
        assertEquals(-1L, FlowWire.admissionNanos(RailixValue.number(5000000000L)));
    }

    @Test
    void aStalledControlFrameWriteAbortsTheConnection() throws Exception {
        final FrameWriteGate output = new FrameWriteGate();
        final CountDownLatch aborted = new CountDownLatch(1);
        try (PeerChannel channel = new PeerChannel(new PeerStreamSocket(InputStream.nullInputStream(), output));
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            final byte[] frame = readyHeartbeat();
            final Future<Boolean> heartbeat = tasks.submit(() -> channel.writeBefore(() -> frame,
                    PeerFrames.MAX_CONTROL_BODY_BYTES, System.nanoTime() + MILLISECONDS.toNanos(500),
                    timers, aborted::countDown));
            try {
                assertTrue(output.headerWritten.await(1, SECONDS));
                assertTrue(aborted.await(2, SECONDS));
            } finally {
                output.resume.countDown();
            }
            heartbeat.get(1, SECONDS);
        }
    }

    @Test
    void invocationBudgetAccountsForTimeWaitingForTheWriter() throws Exception {
        final FrameWriteGate output = new FrameWriteGate();
        final byte[] heartbeat = readyHeartbeat();
        try (PeerChannel channel = new PeerChannel(new PeerStreamSocket(InputStream.nullInputStream(), output));
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor();
             PeerFlowCalls calls = startCalls(channel, () -> { throw new AssertionError("Peer disconnected."); },
                     ignored -> Optional.empty(), timers, new AtomicLong(0))) {
            calls.queueHeartbeat(() -> heartbeat);
            try {
                assertTrue(output.headerWritten.await(1, SECONDS));
                final long deadline = System.nanoTime() + SECONDS.toNanos(5);
                final CompletableFuture<Thread> caller = new CompletableFuture<>();
                final Future<OffloadResult> call = tasks.submit(() -> {
                    caller.complete(Thread.currentThread());
                    return invoke(calls, deadline);
                });
                awaitTimedWait(caller.get(1, SECONDS));
                final long releasedAt = System.nanoTime();
                output.resume.countDown();
                assertTrue(output.flushed.tryAcquire(2, 1, SECONDS));
                final ByteArrayInputStream frames = new ByteArrayInputStream(output.bytes.toByteArray());
                assertEquals(RailixValue.string("heartbeat"), response(frames).values().get("type"));
                final long budget = FlowWire.admissionNanos(response(frames).values().get(FlowWire.ADMISSION_NANOS));
                assertTrue(budget > 0 && budget <= deadline - releasedAt);
                calls.close();
                assertEquals(OffloadResult.Incomplete.UNCERTAIN, call.get(1, SECONDS));
            } finally {
                output.resume.countDown();
            }
        }
    }

    @Test
    void interruptionBeforeDispatchCancelsWithoutWritingAFrame() throws Exception {
        final FrameWriteGate output = new FrameWriteGate();
        final byte[] heartbeat = readyHeartbeat();
        try (PeerChannel channel = new PeerChannel(new PeerStreamSocket(InputStream.nullInputStream(), output));
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor();
             PeerFlowCalls calls = startCalls(channel, () -> { throw new AssertionError("Peer disconnected."); },
                     ignored -> Optional.empty(), timers, new AtomicLong(0))) {
            calls.queueHeartbeat(() -> heartbeat);
            try {
                assertTrue(output.headerWritten.await(1, SECONDS));
                final CompletableFuture<Thread> caller = new CompletableFuture<>();
                final Future<OffloadResult> result = tasks.submit(() -> {
                    caller.complete(Thread.currentThread());
                    return invoke(calls, System.nanoTime() + SECONDS.toNanos(5));
                });
                final Thread source = caller.get(1, SECONDS);
                awaitTimedWait(source);
                source.interrupt();
                assertEquals(OffloadResult.Incomplete.CANCELLED, result.get(1, SECONDS));
            } finally {
                output.resume.countDown();
            }
            assertTrue(output.flushed.tryAcquire(1, SECONDS));
            assertFalse(output.flushed.tryAcquire(100, MILLISECONDS));
            final ByteArrayInputStream frames = new ByteArrayInputStream(output.bytes.toByteArray());
            assertEquals(RailixValue.string("heartbeat"), response(frames).values().get("type"));
            assertEquals(0, frames.available());
        }
    }

    @Test
    void interruptionDuringDispatchLeavesTheFrameIntactAndReportsUncertainty() throws Exception {
        final FrameWriteGate output = new FrameWriteGate();
        final PeerStreamSocket socket = new PeerStreamSocket(InputStream.nullInputStream(), output);
        final AtomicBoolean aborted = new AtomicBoolean();
        try (PeerChannel channel = new PeerChannel(socket);
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor();
             PeerFlowCalls calls = startCalls(channel, () -> aborted.set(true),
                     ignored -> Optional.empty(), timers, new AtomicLong(0))) {
            final CompletableFuture<Thread> caller = new CompletableFuture<>();
            final Future<OffloadResult> result = tasks.submit(() -> {
                caller.complete(Thread.currentThread());
                return invoke(calls, System.nanoTime() + SECONDS.toNanos(5));
            });
            try {
                assertTrue(output.headerWritten.await(1, SECONDS));
                caller.get(1, SECONDS).interrupt();
                assertEquals(OffloadResult.Incomplete.UNCERTAIN, result.get(1, SECONDS));
                assertFalse(socket.isClosed());
            } finally {
                output.resume.countDown();
            }
            assertTrue(output.flushed.tryAcquire(1, SECONDS));
            assertFalse(output.flushed.tryAcquire(100, MILLISECONDS));
            final ByteArrayInputStream frames = new ByteArrayInputStream(output.bytes.toByteArray());
            final Map<String, RailixValue> invocation = response(frames).values();
            assertEquals(RailixValue.string("invoke"), invocation.get("type"));
            assertTrue(MeshUtil.isCanonicalUuid(PeerProtocol.text(invocation.get("id"))));
            assertEquals(0, frames.available());
            assertFalse(aborted.get());
        }
    }

    private static OffloadResult invoke(final PeerFlowCalls calls, final long deadline) {
        return PeerFlowCalls.prepare(PeerChannelTest::emptyContinuation, deadline).apply(calls);
    }

    private static byte[] readyHeartbeat() {
        return PeerProtocol.heartbeat("ready", 1);
    }

    private static FlowContinuation emptyContinuation() {
        return new FlowContinuation("http", 0, RailixValue.object(Map.of()));
    }

    private static void awaitTimedWait(final Thread thread) throws InterruptedException {
        final long waitUntil = System.nanoTime() + SECONDS.toNanos(1);
        while (thread.getState() != Thread.State.TIMED_WAITING && waitUntil - System.nanoTime() > 0) {
            Thread.sleep(1);
        }
        assertEquals(Thread.State.TIMED_WAITING, thread.getState());
    }

    @Test
    void failedConstructionLeavesTheSocketWithItsCaller() throws Exception {
        try (Socket socket = new Socket()) {
            assertThrows(IOException.class, () -> new PeerChannel(socket));
            assertFalse(socket.isClosed());
        }
    }

    @Test
    void refusalUnderInputPressureKeepsTheReaderAvailableWhileTheWriterIsBusy() throws Exception {
        final byte[] heartbeat = readyHeartbeat();
        final FrameWriteGate output = new FrameWriteGate();
        final PeerStreamSocket socket = new PeerStreamSocket(invocationWire(heartbeat), output);
        try (PeerChannel channel = new PeerChannel(socket);
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor();
             PeerFlowCalls calls = startCalls(channel, () -> { throw new AssertionError("Peer disconnected."); },
                     ignored -> { throw new AssertionError("Receiver admitted work."); },
                     timers, new AtomicLong(0))) {
            final PeerConnection peer = new PeerConnection(UUID.randomUUID(), UUID.randomUUID(), calls,
                    () -> assertDoesNotThrow(socket::close));
            calls.queueHeartbeat(() -> heartbeat);
            try {
                assertTrue(output.headerWritten.await(1, SECONDS));
                assertTrue(calls.awaitReplies(System.nanoTime()), "A heartbeat alone is not a pending reply.");
                final Future<RailixValue.ObjectValue> next = tasks.submit(() -> {
                    assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())));
                    return assertInstanceOf(PeerMessage.class, calls.read()).value();
                });
                assertEquals(RailixValue.string("heartbeat"), next.get(1, SECONDS).values().get("type"));
                assertFalse(peer.closeAfterReplies(System.nanoTime()), "The refusal is still queued behind the heartbeat.");
                assertFalse(socket.isClosed());
            } finally {
                output.resume.countDown();
            }
            assertTrue(peer.closeAfterReplies(System.nanoTime() + SECONDS.toNanos(1)));
            assertTrue(socket.isClosed());
            final ByteArrayInputStream frames = new ByteArrayInputStream(output.bytes.toByteArray());
            assertEquals(RailixValue.string("heartbeat"), response(frames).values().get("type"));
            final Map<String, RailixValue> refusal = response(frames).values();
            assertEquals("refused", PeerProtocol.text(refusal.get("type")));
            assertEquals("unavailable", PeerProtocol.text(refusal.get("reason")));
        }
    }

    @Test
    void admittedFlowKeepsRunningAfterTheReplyDeadline() throws Exception {
        final BlockingStep step = new BlockingStep();
        final byte[] invoke = invocationFrame(UUID.randomUUID(), MILLISECONDS.toNanos(500));
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (PeerChannel channel = new PeerChannel(new PeerStreamSocket(frameStream(invoke), output));
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             PeerFlowCalls calls = startCalls(channel, () -> { throw new AssertionError("Peer disconnected."); },
                     ignored -> Optional.of(new AdmittedFlow(step::run, () -> {})),
                     timers, new AtomicLong(1024))) {
            try {
                assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())));
                assertTrue(step.running.await(1, SECONDS));
                assertFalse(step.finished.await(1, SECONDS));
            } finally {
                step.resume.countDown();
            }
            assertTrue(calls.awaitReplies(System.nanoTime() + SECONDS.toNanos(1)));
            assertFalse(step.interrupted.get());
            assertEquals(0, output.size());
        }
    }

    @Test
    void admittedFlowKeepsRunningAfterTheIngressConnectionCloses() throws Exception {
        final BlockingStep step = new BlockingStep();
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final AtomicLong remainingInputBytes = new AtomicLong(1024);
        try (PeerChannel channel = new PeerChannel(new PeerStreamSocket(invocationWire(), output));
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor()) {
            final PeerFlowCalls calls = startCalls(channel, () -> { throw new AssertionError("Peer disconnected."); },
                    ignored -> Optional.of(new AdmittedFlow(step::run, () -> {})), timers, remainingInputBytes);
            try {
                try (calls) {
                    assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())));
                    assertTrue(step.running.await(1, SECONDS));
                }
                assertFalse(step.finished.await(200, MILLISECONDS));
            } finally {
                step.resume.countDown();
            }
            assertTrue(calls.awaitReplies(System.nanoTime() + SECONDS.toNanos(1)));
            assertFalse(step.interrupted.get());
            assertEquals(1024, remainingInputBytes.get());
            assertEquals(0, output.size());
        }
    }

    @Test
    void matchesOutOfOrderRepliesToTheCallersOnOneChannel() throws Exception {
        final RunResult firstResult = success("first");
        final RunResult secondResult = new RunResult.Completed(RailixValue.object(Map.of()),
                List.of(new RunResult.PathResult("branch", "next", success("second"))));
        final FrameWriteGate output = new FrameWriteGate();
        output.resume.countDown();
        try (PipedInputStream replies = new PipedInputStream();
             DataOutputStream peer = new DataOutputStream(new PipedOutputStream(replies));
             PeerChannel channel = new PeerChannel(new PeerStreamSocket(replies, output));
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor();
             PeerFlowCalls calls = startCalls(channel, () -> { throw new AssertionError("Peer disconnected."); },
                     ignored -> Optional.empty(), timers, new AtomicLong(0))) {
            final long deadline = System.nanoTime() + SECONDS.toNanos(5);
            final Future<OffloadResult> first = tasks.submit(() ->
                    invoke(calls, deadline));
            assertTrue(output.flushed.tryAcquire(1, SECONDS));
            final Future<OffloadResult> second = tasks.submit(() ->
                    invoke(calls, deadline));
            assertTrue(output.flushed.tryAcquire(1, SECONDS));
            final ByteArrayInputStream requests = new ByteArrayInputStream(output.bytes.toByteArray());
            final String firstId = PeerProtocol.text(response(requests).values().get("id"));
            final String secondId = PeerProtocol.text(response(requests).values().get("id"));

            assertTrue(PeerFrames.write(peer, FlowWire.encodeOutcome(secondId, secondResult), PeerFrames.MAX_DATA_BODY_BYTES));
            assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())));
            assertEquals(new OffloadResult.Completed(secondResult), second.get(1, SECONDS));
            assertFalse(first.isDone());
            assertTrue(PeerFrames.write(peer, FlowWire.encodeOutcome(firstId, firstResult), PeerFrames.MAX_DATA_BODY_BYTES));
            assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())));
            assertEquals(new OffloadResult.Completed(firstResult), first.get(1, SECONDS));
        }
    }

    @Test
    void anOversizedChildResultBecomesOneTerminalFailure() throws IOException {
        final RunResult child = success("x".repeat(PeerFrames.MAX_DATA_BODY_BYTES));
        final RunResult completed = new RunResult.Completed(RailixValue.object(Map.of()),
                List.of(new RunResult.PathResult("branch", "next", child)));
        final byte[] encoded = FlowWire.encodeOutcome(UUID.randomUUID().toString(), completed);
        final RailixValue payload = response(frameStream(encoded)).values().get("payload");

        final RunResult.Failed outcome = assertInstanceOf(RunResult.Failed.class,
                FlowWire.decodeOutcome(payload).orElseThrow());
        assertEquals(MeshErrors.FLOW_RESULT_INVALID, outcome.failure().code());
    }

    private static RunResult success(final String value) {
        final RailixValue.ObjectValue result = RailixValue.object(Map.of("value", RailixValue.string(value)));
        return new RunResult.Succeeded(result);
    }

    @Test
    void aTimelyOutcomeSettlesTheCallBeforeTheWriterReturns() throws Exception {
        final CountDownLatch bodyWritten = new CountDownLatch(1);
        final CountDownLatch finishWrite = new CountDownLatch(1);
        final ByteArrayOutputStream output = new ByteArrayOutputStream() {
            @Override
            public void flush() throws IOException {
                bodyWritten.countDown();
                try {
                    if (!finishWrite.await(5, SECONDS)) {
                        throw new IOException("Test did not release the writer.");
                    }
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
        };
        try (PipedInputStream input = new PipedInputStream();
             DataOutputStream peer = new DataOutputStream(new PipedOutputStream(input));
             PeerChannel channel = new PeerChannel(new PeerStreamSocket(input, output));
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor();
             PeerFlowCalls calls = startCalls(channel, () -> { throw new AssertionError("Peer disconnected."); },
                     ignored -> Optional.empty(), timers, new AtomicLong(0))) {
            final Future<OffloadResult> call = tasks.submit(() -> invoke(calls, System.nanoTime() + SECONDS.toNanos(5)));
            try {
                assertTrue(bodyWritten.await(1, SECONDS));
                final String invocationId = PeerProtocol.text(response(output).values().get("id"));
                final RunResult outcome = success("received");
                assertTrue(PeerFrames.write(peer, FlowWire.encodeOutcome(invocationId, outcome), PeerFrames.MAX_DATA_BODY_BYTES));
                assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())));
                assertEquals(new OffloadResult.Completed(outcome), call.get(1, SECONDS));
            } finally {
                finishWrite.countDown();
            }
        }
    }

    @Test
    void releasesAdmissionAndReturnsARefusalWhenTheApplicationDeclines() throws Exception {
        final FrameWriteGate output = new FrameWriteGate();
        output.resume.countDown();
        final CountDownLatch released = new CountDownLatch(1);
        try (PeerChannel channel = new PeerChannel(new PeerStreamSocket(invocationWire(), output));
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             PeerFlowCalls calls = startCalls(channel, () -> { throw new AssertionError("Peer disconnected."); },
                     ignored -> Optional.of(new AdmittedFlow(Optional::empty, released::countDown)),
                     timers, new AtomicLong(1024))) {
            assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())));
            assertTrue(released.await(1, SECONDS));
            assertTrue(output.flushed.tryAcquire(1, SECONDS));
            final Map<String, RailixValue> reply = response(output.bytes).values();
            assertEquals("refused", PeerProtocol.text(reply.get("type")));
            assertEquals("unavailable", PeerProtocol.text(reply.get("reason")));
        }
    }

    @Test
    void theFlowSlotReturnsAtHandoffWhileDrainStillWaitsForTheReply() throws Exception {
        final FrameWriteGate output = new FrameWriteGate();
        final Semaphore execution = new Semaphore(1);
        final CountDownLatch released = new CountDownLatch(1);
        final RunResult result = success("finished");
        final byte[] invoke = invocationFrame(UUID.randomUUID(), SECONDS.toNanos(5));
        try (PeerChannel channel = new PeerChannel(new PeerStreamSocket(frameStream(invoke, invoke), output));
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             PeerFlowCalls calls = startCalls(channel, () -> { throw new AssertionError("Peer disconnected."); },
                     ignored -> {
                         assertTrue(execution.tryAcquire());
                         return Optional.of(new AdmittedFlow(() -> Optional.of(result), () -> {
                             execution.release();
                             released.countDown();
                         }));
                     }, timers, new AtomicLong(1024))) {
            try {
                assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())));
                assertTrue(output.headerWritten.await(1, SECONDS));
                assertTrue(released.await(1, SECONDS));
                assertTrue(execution.tryAcquire());
                assertFalse(calls.awaitReplies(System.nanoTime() + MILLISECONDS.toNanos(100)));
                assertFalse(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())),
                        "A duplicate invocation must be rejected while its reply is being written.");
            } finally {
                output.resume.countDown();
            }
            assertTrue(calls.awaitReplies(System.nanoTime() + SECONDS.toNanos(1)));
            assertEquals(result, FlowWire.decodeOutcome(response(output.bytes).values().get("payload")).orElseThrow());
        }
    }

    @Test
    void aStalledConnectionLeavesAnotherConnectionsReplyAvailable() throws Exception {
        final int peerCapacity = 4;
        final FrameWriteGate stalled = new FrameWriteGate();
        final FrameWriteGate healthy = new FrameWriteGate();
        healthy.resume.countDown();
        final RunResult result = success("healthy");
        try (PeerChannel first = new PeerChannel(new PeerStreamSocket(InputStream.nullInputStream(), stalled));
             PeerChannel second = new PeerChannel(new PeerStreamSocket(invocationWire(), healthy));
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             ExecutorService sources = Executors.newVirtualThreadPerTaskExecutor();
             PeerFlowCalls toStalled = new PeerFlowCalls(first, stalled.resume::countDown, BUILD,
                     ignored -> Optional.empty(), timers, 1, new AtomicLong(1024));
             PeerFlowCalls toHealthy = startCalls(second, () -> { throw new AssertionError("Peer disconnected."); },
                     ignored -> Optional.of(new AdmittedFlow(() -> Optional.of(result), () -> {})),
                     timers, new AtomicLong(1024))) {
            toStalled.startWriter(peerCapacity);
            final long deadline = System.nanoTime() + SECONDS.toNanos(5);
            try {
                sources.submit(() -> invoke(toStalled, deadline));
                assertTrue(stalled.headerWritten.await(1, SECONDS));
                final CountDownLatch preparing = new CountDownLatch(peerCapacity - 1);
                for (int i = 1; i < peerCapacity; i++) {
                    sources.submit(() -> PeerFlowCalls.prepare(() -> {
                        preparing.countDown();
                        return emptyContinuation();
                    }, deadline).apply(toStalled));
                }
                assertTrue(preparing.await(1, SECONDS), "All configured write slots should be available");
                assertEquals(OffloadResult.Incomplete.NOT_ADMITTED, PeerFlowCalls.prepare(() -> {
                    throw new AssertionError("Prepared an invocation while every write slot was occupied.");
                }, deadline).apply(toStalled));

                assertTrue(toHealthy.receive(assertInstanceOf(PeerMessage.class, toHealthy.read())));
                assertTrue(healthy.flushed.tryAcquire(1, SECONDS));
                assertEquals(1, stalled.resume.getCount());
                assertEquals(result, FlowWire.decodeOutcome(response(healthy.bytes).values().get("payload")).orElseThrow());
            } finally {
                stalled.resume.countDown();
            }
            assertTrue(stalled.flushed.tryAcquire(peerCapacity, 1, SECONDS));
        }
    }

    @Test
    void refusesBeforeExecutionWhenTheConnectionHasNoReplyCapacity() throws Exception {
        final UUID first = UUID.randomUUID();
        final UUID second = UUID.randomUUID();
        final UUID third = UUID.randomUUID();
        final long budget = SECONDS.toNanos(5);
        final InputStream requests = frameStream(invocationFrame(first, budget), invocationFrame(second, budget),
                invocationFrame(third, budget), invocationFrame(third, budget));
        final FrameWriteGate output = new FrameWriteGate();
        final AtomicInteger admissions = new AtomicInteger();
        try (PeerChannel channel = new PeerChannel(new PeerStreamSocket(requests, output));
             ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
             PeerFlowCalls calls = startCalls(channel, () -> { throw new AssertionError("Peer disconnected."); },
                     ignored -> {
                         admissions.incrementAndGet();
                         return Optional.of(new AdmittedFlow(() -> Optional.of(success("accepted")), () -> {}));
                     }, timers, new AtomicLong(4096))) {
            try {
                assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())));
                assertTrue(output.headerWritten.await(1, SECONDS));
                assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())));
                assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())));
                assertEquals(2, admissions.get());
            } finally {
                output.resume.countDown();
            }
            assertTrue(output.flushed.tryAcquire(3, 1, SECONDS));
            final ByteArrayInputStream frames = new ByteArrayInputStream(output.bytes.toByteArray());
            final Map<String, String> terminal = new HashMap<>();
            for (int index = 0; index < 3; index++) {
                final Map<String, RailixValue> reply = response(frames).values();
                terminal.put(PeerProtocol.text(reply.get("id")), PeerProtocol.text(reply.get("type")));
            }
            assertEquals(Map.of(first.toString(), "outcome", second.toString(), "outcome",
                    third.toString(), "refused"), terminal);
            assertTrue(calls.awaitReplies(System.nanoTime() + SECONDS.toNanos(1)));
            assertTrue(calls.receive(assertInstanceOf(PeerMessage.class, calls.read())),
                    "A refused invocation ID must be available once capacity returns.");
            assertEquals(3, admissions.get());
            assertTrue(calls.awaitReplies(System.nanoTime() + SECONDS.toNanos(1)));
        }
    }

    private static ByteArrayInputStream invocationWire(final byte[]... additionalFrames) throws IOException {
        final ByteArrayOutputStream wire = new ByteArrayOutputStream();
        final DataOutputStream frames = new DataOutputStream(wire);
        PeerFrames.write(frames, invocationFrame(UUID.randomUUID(), SECONDS.toNanos(5)), PeerFrames.MAX_DATA_BODY_BYTES);
        for (final byte[] frame : additionalFrames) {
            PeerFrames.write(frames, frame, PeerFrames.MAX_CONTROL_BODY_BYTES);
        }
        return new ByteArrayInputStream(wire.toByteArray());
    }

    private static PeerFlowCalls startCalls(final PeerChannel channel, final Runnable abort,
            final Function<FlowContinuation, Optional<AdmittedFlow>> admit,
            final ScheduledExecutorService timers, final AtomicLong remainingInputBytes) {
        final PeerFlowCalls calls = new PeerFlowCalls(channel, abort, BUILD, admit, timers, 2, remainingInputBytes);
        calls.startWriter(2);
        return calls;
    }

    private static byte[] invocationFrame(final UUID id, final long budget) {
        final byte[] frame = FlowWire.encodeInvocation(emptyContinuation(), id.toString(), BUILD);
        return FlowWire.stampAdmissionBudgetInPlace(frame, budget);
    }

    private static ByteArrayInputStream frameStream(final byte[]... bodies) throws IOException {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final DataOutputStream frames = new DataOutputStream(output);
        for (final byte[] body : bodies) {
            PeerFrames.write(frames, body, PeerFrames.MAX_DATA_BODY_BYTES);
        }
        return new ByteArrayInputStream(output.toByteArray());
    }

    private static RailixValue.ObjectValue response(final ByteArrayOutputStream output) throws IOException {
        return response(new ByteArrayInputStream(output.toByteArray()));
    }

    private static RailixValue.ObjectValue response(final InputStream input) throws IOException {
        final FrameRead frame = PeerFrames.read(input, ByteBuffer.allocate(Integer.BYTES), PeerFrames.MAX_CONTROL_BODY_BYTES,
                byte[]::new);
        final byte[] bytes = assertInstanceOf(FrameBody.class, frame).bytes();
        final RailixJson.Result document = RailixJson.parseDocument(new String(bytes, StandardCharsets.UTF_8));
        return assertInstanceOf(RailixValue.ObjectValue.class, assertInstanceOf(RailixJson.Parsed.class, document).value());
    }

    @ParameterizedTest
    @CsvSource({
            "'', END_OF_STREAM, , 0",
            "0001, TRUNCATED_HEADER, , 0",
            "0000000201, TRUNCATED_BODY, 2, 0",
            "00000000aa, INVALID_LENGTH, , 1",
            "00010001aa, INVALID_LENGTH, , 1",
            "ffffffffaa, INVALID_LENGTH, , 1"
    })
    void closesOnTerminalFrameReads(final String bytes, final FrameReadStatus reason,
                                    final Integer requestedBytes, final int unreadBytes) throws Exception {
        final ByteArrayInputStream input = new ByteArrayInputStream(wire(bytes));
        final PeerStreamSocket socket = new PeerStreamSocket(input, OutputStream.nullOutputStream());
        final ArrayList<Integer> requests = new ArrayList<Integer>();
        try (PeerChannel channel = new PeerChannel(socket)) {
            assertEquals(reason, channel.read(PeerFrames.MAX_CONTROL_BODY_BYTES, size -> {
                requests.add(size);
                return new byte[size];
            }));
            assertEquals(requestedBytes == null ? List.of() : List.of(requestedBytes), requests);
            assertEquals(unreadBytes, input.available());
            assertTrue(socket.isClosed());
        }
    }

    @Test
    void closesWithoutReadingTheBodyWhenCapacityIsUnavailable() throws Exception {
        final ByteArrayInputStream input = new ByteArrayInputStream(wire("00000002aabb"));
        final PeerStreamSocket socket = new PeerStreamSocket(input, OutputStream.nullOutputStream());
        try (PeerChannel channel = new PeerChannel(socket)) {
            assertEquals(FrameReadStatus.BODY_UNAVAILABLE, channel.read(2, size -> {
                assertEquals(2, size);
                return PeerFrames.NO_BODY;
            }));
            assertEquals(2, input.available());
            assertTrue(socket.isClosed());
        }
    }

    @Test
    void closesSocketAfterAPartialWrite() throws Exception {
        final HeaderOnlyOutputStream output = new HeaderOnlyOutputStream();
        final PeerStreamSocket socket = new PeerStreamSocket(InputStream.nullInputStream(), output);
        try (PeerChannel channel = new PeerChannel(socket)) {
            assertSame(output.failure, assertThrows(IOException.class, () -> channel.write(new byte[]{42}, 1)));
            assertArrayEquals(wire("00000001"), output.bytes.toByteArray());
            assertTrue(socket.isClosed());
        }
    }

    private static byte[] wire(final String bytes) {
        return HexFormat.of().parseHex(bytes);
    }

    private static final class BlockingStep {
        private final CountDownLatch running = new CountDownLatch(1);
        private final CountDownLatch finished = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private final AtomicBoolean interrupted = new AtomicBoolean();

        private Optional<RunResult> run() {
            running.countDown();
            try {
                assertTrue(resume.await(5, SECONDS));
                return Optional.of(success("completed"));
            } catch (final InterruptedException cancelled) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
                return Optional.of(new RunResult.Cancelled());
            } finally {
                finished.countDown();
            }
        }
    }
}

final class PeerStreamSocket extends Socket {
    private final InputStream input;
    private final OutputStream output;

    PeerStreamSocket(final InputStream input, final OutputStream output) {
        this.input = input;
        this.output = output;
    }

    @Override
    public InputStream getInputStream() {
        return input;
    }

    @Override
    public OutputStream getOutputStream() {
        return output;
    }
}

final class FrameWriteGate extends OutputStream {
    final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    final CountDownLatch headerWritten = new CountDownLatch(1);
    final CountDownLatch resume = new CountDownLatch(1);
    final Semaphore flushed = new Semaphore(0);

    @Override
    public void flush() {
        flushed.release();
    }

    @Override
    public void write(final int value) throws IOException {
        write(new byte[]{(byte) value}, 0, 1);
    }

    @Override
    public void write(final byte[] source, final int offset, final int length) throws IOException {
        bytes.write(source, offset, length);
        if (bytes.size() == Integer.BYTES) {
            headerWritten.countDown();
            try {
                if (!resume.await(5, SECONDS)) {
                    throw new IOException("Test did not release the frame header.");
                }
            } catch (final InterruptedException interruption) {
                Thread.currentThread().interrupt();
                throw new IOException("Test interrupted the frame write.", interruption);
            }
        }
    }
}

final class HeaderOnlyOutputStream extends OutputStream {
    final ByteArrayOutputStream bytes = new ByteArrayOutputStream(Integer.BYTES);
    final IOException failure = new IOException("Test stopped the stream after the header.");

    @Override
    public void write(final int value) throws IOException {
        if (bytes.size() == Integer.BYTES) {
            throw failure;
        }
        bytes.write(value);
    }
}
