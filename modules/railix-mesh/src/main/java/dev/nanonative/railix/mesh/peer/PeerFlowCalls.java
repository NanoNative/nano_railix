package dev.nanonative.railix.mesh.peer;

import dev.nanonative.railix.core.project.FlowContinuation;
import dev.nanonative.railix.core.runtime.RunResult;
import dev.nanonative.railix.core.value.RailixJson;
import dev.nanonative.railix.core.value.RailixValue;
import dev.nanonative.railix.mesh.AdmittedFlow;
import dev.nanonative.railix.mesh.MeshUtil;
import dev.nanonative.railix.mesh.OffloadResult;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

import static dev.nanonative.railix.mesh.OffloadResult.Incomplete.CANCELLED;
import static dev.nanonative.railix.mesh.OffloadResult.Incomplete.NOT_ADMITTED;
import static dev.nanonative.railix.mesh.OffloadResult.Incomplete.UNCERTAIN;

/** Correlates calls on one authenticated peer channel. The session reader owns incoming frames. */
public final class PeerFlowCalls implements AutoCloseable {
    private static final int MAX_PENDING_REFUSALS = 100;
    private static final Set<String> REFUSALS = Set.of("build-mismatch", "expired", "unavailable");

    private final PeerChannel channel;
    private final Runnable abort;
    private final String build;
    private final Function<FlowContinuation, Optional<AdmittedFlow>> admit;
    private final AtomicLong remainingInputBytes;
    private final int flowCapacity;
    private final PeerWriter writer;
    private final Semaphore invocationWrites = new Semaphore(0);
    private final Semaphore replies;
    private final Semaphore refusals = new Semaphore(MAX_PENDING_REFUSALS);
    private final Semaphore heartbeats = new Semaphore(1);
    private final Map<String, OutgoingCall> outgoing = new ConcurrentHashMap<>();
    private final Set<String> incoming = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    PeerFlowCalls(final PeerChannel channel, final Runnable abort, final String build,
                  final Function<FlowContinuation, Optional<AdmittedFlow>> admit,
                  final ScheduledExecutorService timers, final int flowCapacity, final AtomicLong remainingInputBytes) {
        this.channel = channel;
        this.abort = abort;
        this.build = build;
        this.admit = admit;
        this.remainingInputBytes = remainingInputBytes;
        this.flowCapacity = flowCapacity;
        replies = new Semaphore(flowCapacity);
        writer = new PeerWriter(channel, timers, abort);
    }

    void startWriter(final int peerCapacity) {
        writer.start();
        invocationWrites.release(peerCapacity);
    }

    /**
     * Binds one invocation to an ingress deadline, allowing sequential attempts after known non-admission.
     * The caller holds the destination's offload slot for the duration of each attempt.
     * @param continuation captures the input once a writer buffer is available
     * @param deadline absolute deadline on the local monotonic clock
     * @return an operation that tries the invocation on one selected peer
     */
    public static Function<PeerFlowCalls, OffloadResult> prepare(final Supplier<FlowContinuation> continuation,
                                                               final long deadline) {
        final InvocationFrame invocation = new InvocationFrame(continuation);
        return calls -> calls.writeAndAwaitReply(invocation, deadline);
    }

    private OffloadResult writeAndAwaitReply(final InvocationFrame invocation, final long deadline) {
        if (Thread.currentThread().isInterrupted()) {
            return CANCELLED;
        }
        if (closed || !invocationWrites.tryAcquire()) {
            return Thread.currentThread().isInterrupted() ? CANCELLED : NOT_ADMITTED;
        }
        boolean queued = false;
        OutgoingCall call = null;
        try {
            call = new OutgoingCall(deadline);
            queued = queueInvocation(invocation, call);
            if (queued) {
                return awaitReply(call);
            }
            return Thread.currentThread().isInterrupted() ? CANCELLED : NOT_ADMITTED;
        } finally {
            if (call != null) {
                outgoing.remove(invocation.id, call);
            }
            if (!queued) {
                invocationWrites.release();
            }
        }
    }

    private OffloadResult awaitReply(final OutgoingCall call) {
        final long deadline = call.deadline;
        try {
            final OffloadResult reply = call.reply.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (reply == NOT_ADMITTED) {
                // Only a retry needs the previous writer to release the shared frame.
                call.written.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            }
            return reply;
        } catch (final ExecutionException failure) {
            return UNCERTAIN;
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return abandonInvocation(call, CANCELLED);
        } catch (final TimeoutException expired) {
            return abandonInvocation(call, NOT_ADMITTED);
        }
    }

    private boolean queueInvocation(final InvocationFrame invocation, final OutgoingCall call) {
        if (call.deadline - System.nanoTime() <= 0) {
            return false;
        }
        final byte[] frame = invocation.encode(build);
        if (frame.length == 0 || Thread.currentThread().isInterrupted()) {
            return false;
        }
        outgoing.put(invocation.id, call);
        call.write = new PeerWrite(() -> call.prepare(frame),
                PeerFrames.MAX_DATA_BODY_BYTES, writeDeadline(call.deadline),
                status -> completeInvocationWrite(call, status));
        return writer.offer(call.write);
    }

    private void completeInvocationWrite(final OutgoingCall call, final PeerWrite.Status status) {
        invocationWrites.release();
        switch (status) {
            case SKIPPED -> call.reply.complete(NOT_ADMITTED);
            case FAILED -> call.abandon(NOT_ADMITTED);
            case WRITTEN -> { }
        }
        call.written.countDown();
    }

    private OffloadResult abandonInvocation(final OutgoingCall call, final OffloadResult unsent) {
        final OffloadResult reply = call.abandon(unsent);
        if (reply == NOT_ADMITTED || reply == CANCELLED) {
            writer.remove(call.write);
        }
        return reply;
    }

    FrameRead read() throws IOException, InterruptedException {
        final FrameRead frame = channel.read(PeerFrames.MAX_DATA_BODY_BYTES, byte[]::new);
        if (!(frame instanceof FrameBody body)) {
            return frame;
        }
        if (PeerProtocol.parse(body) instanceof RailixJson.Parsed parsed
                && parsed.value() instanceof RailixValue.ObjectValue message) {
            return new PeerMessage(message, body.bytes().length, body.headerReceivedNanos());
        }
        return FrameReadStatus.INVALID_MESSAGE;
    }

    boolean receive(final PeerMessage message) {
        final Map<String, RailixValue> fields = message.value().values();
        final String id = PeerProtocol.text(fields.get("id"));
        final String type = PeerProtocol.text(fields.get("type"));
        if (type.equals("invoke")) {
            return MeshUtil.isCanonicalUuid(id) && receiveInvoke(id, message);
        }
        if (fields.size() != 3 || id.length() != MeshUtil.UUID_TEXT_LENGTH) {
            return false;
        }
        final OutgoingCall pending = outgoing.get(id);
        switch (type) {
            case "refused" -> {
                if (message.bodyBytes() > PeerFrames.MAX_CONTROL_BODY_BYTES || !REFUSALS.contains(PeerProtocol.text(fields.get("reason")))) {
                    return false;
                }
                if (pending != null) {
                    pending.receive(NOT_ADMITTED);
                    return true;
                }
            }
            case "outcome" -> {
                if (pending != null) {
                    return receiveOutcome(pending, fields.get("payload"));
                }
            }
            default -> { return false; }
        }
        // No call is waiting for this reply. Ignore it if the invocation ID is well formed.
        return MeshUtil.isCanonicalUuid(id);
    }

    private boolean receiveInvoke(final String id, final PeerMessage message) {
        final Map<String, RailixValue> fields = message.value().values();
        if (!fields.keySet().equals(FlowWire.INVOCATION_FIELDS)) {
            return false;
        }
        if (!build.equals(PeerProtocol.text(fields.get(FlowWire.LOGICAL_BUILD_ID)))) {
            refuseInvocation(id, "build-mismatch");
            return true;
        }
        if (!incoming.add(id)) {
            return false;
        }
        boolean started = false;
        try {
            final long remaining = FlowWire.admissionNanos(fields.get(FlowWire.ADMISSION_NANOS));
            final String trigger = PeerProtocol.text(fields.get(FlowWire.TRIGGER));
            if (remaining < 0 || trigger.isBlank()
                    || !(fields.get(FlowWire.TRIGGER_OUTCOME) instanceof RailixValue.NumberValue outcome)
                    || !PeerProtocol.isNonNegativeInt(outcome)
                    || !(fields.get(FlowWire.INPUT) instanceof RailixValue.ObjectValue input)
                    || input.values().containsKey("runtime") || !FlowWire.fitsInvocationLimits(input)) {
                return false;
            }
            final long deadline = message.headerReceivedNanos() + remaining;
            final FlowContinuation continuation = new FlowContinuation(trigger, outcome.value().intValue(), input);
            started = tryStartIncoming(id, continuation, deadline, message.bodyBytes());
            return true;
        } finally {
            if (!started) {
                incoming.remove(id);
            }
        }
    }

    private boolean tryStartIncoming(final String id, final FlowContinuation continuation,
                                     final long deadline, final int reserved) {
        if (!tryReserveReply(reserved)) {
            refuseInvocation(id, "unavailable");
            return false;
        }
        boolean started = false;
        try {
            if (deadline - System.nanoTime() <= 0) {
                refuseInvocation(id, "expired");
                return false;
            }
            final Optional<AdmittedFlow> flow = admit.apply(continuation);
            if (flow.isEmpty()) {
                refuseInvocation(id, "unavailable");
                return false;
            }
            startIncoming(id, flow.orElseThrow(), deadline, reserved);
            started = true;
            return true;
        } finally {
            if (!started) {
                remainingInputBytes.addAndGet(reserved);
                replies.release();
            }
        }
    }

    private boolean tryReserveReply(final int inputBytes) {
        if (!replies.tryAcquire()) {
            return false;
        }
        final long before = remainingInputBytes.getAndAccumulate(inputBytes,
                (available, requested) -> available >= requested ? available - requested : available);
        if (before >= inputBytes) {
            return true;
        }
        replies.release();
        return false;
    }

    private void startIncoming(final String id, final AdmittedFlow flow, final long deadline, final int reserved) {
        boolean started = false;
        try {
            Thread.ofVirtual().name("railix-mesh-flow").start(() -> execute(id, flow, deadline, reserved));
            started = true;
        } finally {
            if (!started) {
                flow.close();
            }
        }
    }

    private void execute(final String id, final AdmittedFlow flow, final long deadline, final int reserved) {
        boolean queued = false;
        try (flow) {
            // The admission deadline limits replies. The application owns execution once admitted.
            final Optional<RunResult> result = flow.execute().get();
            if (closed || deadline - System.nanoTime() <= 0) {
                return;
            }
            if (Thread.currentThread().isInterrupted()
                    && (result.isEmpty() || !(result.orElseThrow() instanceof RunResult.Cancelled))) {
                return;
            }
            queued = queueReply(id, result, deadline);
        } catch (final RuntimeException disconnected) {
            abort.run();
        } finally {
            remainingInputBytes.addAndGet(reserved);
            if (!queued) {
                releaseReply(id);
            }
        }
    }

    private boolean queueReply(final String id, final Optional<RunResult> result, final long deadline) {
        final byte[] frame = result.isPresent()
                ? FlowWire.encodeOutcome(id, result.orElseThrow()) : PeerProtocol.refusal(id, "unavailable");
        return writer.offer(new PeerWrite(() -> frame, PeerFrames.MAX_DATA_BODY_BYTES,
                writeDeadline(deadline), ignored -> releaseReply(id)));
    }

    private void releaseReply(final String id) {
        incoming.remove(id);
        replies.release();
    }

    /**
     * Waits for Flow replies and early refusals after application admission has stopped.
     * @param deadline absolute drain deadline on the local monotonic clock
     * @return whether all reply reservations were returned within the drain budget
     * @throws InterruptedException if the drain is interrupted
     */
    public boolean awaitReplies(final long deadline) throws InterruptedException {
        return awaitReplies(deadline, () -> {});
    }

    boolean awaitReplies(final long deadline, final Runnable whenDrained) throws InterruptedException {
        if (!acquireBefore(replies, flowCapacity, deadline)) {
            return false;
        }
        boolean refusalsAcquired = false;
        try {
            refusalsAcquired = acquireBefore(refusals, MAX_PENDING_REFUSALS, deadline);
            if (refusalsAcquired) {
                // Holding both reservations prevents a new reply from racing with disconnect.
                whenDrained.run();
            }
            return refusalsAcquired;
        } finally {
            if (refusalsAcquired) {
                refusals.release(MAX_PENDING_REFUSALS);
            }
            replies.release(flowCapacity);
        }
    }

    private static boolean acquireBefore(final Semaphore slots, final int permits, final long deadline) throws InterruptedException {
        return slots.tryAcquire(permits, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    }

    private static boolean receiveOutcome(final OutgoingCall pending, final RailixValue payload) {
        final Optional<RunResult> result = FlowWire.decodeOutcome(payload);
        if (result.isEmpty()) {
            return false;
        }
        pending.receive(new OffloadResult.Completed(result.orElseThrow()));
        return true;
    }

    private void refuseInvocation(final String id, final String reason) {
        // The session keeps reading even if the refusal queue was full.
        queueControl(refusals, () -> PeerProtocol.refusal(id, reason));
    }

    private static long writeDeadline(final long deadline) {
        final long now = System.nanoTime();
        return now + Math.min(deadline - now, PeerChannel.WRITE_NANOS);
    }

    void queueHeartbeat(final Supplier<byte[]> heartbeat) {
        queueControl(heartbeats, heartbeat);
    }

    private void queueControl(final Semaphore slots, final Supplier<byte[]> frame) {
        if (closed || !slots.tryAcquire()) {
            return;
        }
        final long deadline = System.nanoTime() + PeerChannel.WRITE_NANOS;
        final PeerWrite write = new PeerWrite(frame, PeerFrames.MAX_CONTROL_BODY_BYTES,
                deadline, ignored -> slots.release());
        if (!writer.offer(write)) {
            slots.release();
        }
    }

    @Override
    public void close() {
        closed = true;
        writer.close();
        outgoing.values().forEach(call -> call.abandon(NOT_ADMITTED));
    }

    /** The ingress prepares at most one body. A completed write releases it for the next attempt. */
    private static final class InvocationFrame {
        private final String id = UUID.randomUUID().toString();
        private Supplier<FlowContinuation> continuation;
        private byte[] frame = PeerFrames.NO_BODY;

        private InvocationFrame(final Supplier<FlowContinuation> continuation) {
            this.continuation = continuation;
        }

        private byte[] encode(final String build) {
            if (continuation != null) {
                frame = FlowWire.encodeInvocation(continuation.get(), id, build);
                continuation = null;
            }
            return frame;
        }
    }

    /** Orders receipt of a reply and the caller's departure with the writer claiming the frame. */
    private static final class OutgoingCall {
        private final long deadline;
        private final CompletableFuture<OffloadResult> reply = new CompletableFuture<>();
        private final CountDownLatch written = new CountDownLatch(1);
        private PeerWrite write;
        private boolean abandoned;
        private boolean writeStarted;

        private OutgoingCall(final long deadline) {
            this.deadline = deadline;
        }

        private synchronized byte[] prepare(final byte[] frame) {
            if (abandoned) {
                return PeerFrames.NO_BODY;
            }
            writeStarted = true;
            return FlowWire.stampAdmissionBudgetInPlace(frame, deadline - System.nanoTime());
        }

        private synchronized void receive(final OffloadResult received) {
            if (deadline - System.nanoTime() > 0) {
                reply.complete(received);
            }
        }

        private synchronized OffloadResult abandon(final OffloadResult unsent) {
            abandoned = true;
            final OffloadResult fallback = writeStarted ? UNCERTAIN : unsent;
            // Keep the first reply if one already arrived.
            reply.complete(fallback);
            return reply.getNow(fallback);
        }
    }
}
