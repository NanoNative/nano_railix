package dev.nanonative.railix.mesh;

import dev.nanonative.railix.core.runtime.RunResult;

/** What ingress knows about the result or admission of a remote invocation. */
public sealed interface OffloadResult permits OffloadResult.Incomplete, OffloadResult.Completed {
    /** Outcomes for which the peer returned no Flow result. */
    enum Incomplete implements OffloadResult {
        NOT_ADMITTED, // No execution was admitted. Ingress may try another peer.
        CANCELLED,    // Ingress cancelled before possible admission.
        UNCERTAIN     // Admission was possible and the peer outcome is unavailable.
    }

    /** @param result the terminal Flow outcome returned by an admitting peer */
    record Completed(RunResult result) implements OffloadResult {}
}
