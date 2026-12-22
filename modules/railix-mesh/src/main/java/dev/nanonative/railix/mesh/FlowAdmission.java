package dev.nanonative.railix.mesh;

import dev.nanonative.railix.core.project.FlowContinuation;

import java.time.Duration;
import java.util.Optional;

/** Checks the receiver's deadline and claims an execution slot in the same critical section. */
@FunctionalInterface
public interface FlowAdmission {
    /** Minimum remaining budget that a new offload attempt or receiver admission must exceed. */
    long MARGIN_NANOS = Duration.ofMillis(10).toNanos();

    /**
     * @param continuation the Flow requested by the peer
     * @param deadline the invocation deadline on the receiver's monotonic clock
     * @return the reserved Flow, or empty if admission was declined
     */
    Optional<AdmittedFlow> tryAdmit(FlowContinuation continuation, long deadline);
}
