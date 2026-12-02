package dev.nanonative.railix.mesh;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** An authenticated peer's advertised readiness and capacity. */
public record PeerStatus(UUID incarnationId, Phase phase, PeerEndpoint advertisedEndpoint,
                         int availableFlowSlots, Optional<String> offloadFlow) {
    public PeerStatus {
        Objects.requireNonNull(incarnationId, "incarnationId");
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(advertisedEndpoint, "advertisedEndpoint");
        Objects.requireNonNull(offloadFlow, "offloadFlow");
        if (availableFlowSlots < 0) {
            throw new IllegalArgumentException("Available Flow slots must be non-negative.");
        }
    }

    /** Readiness and free slots advertised by the local replica. */
    public record Availability(Phase phase, int availableFlowSlots) {}

    public enum Phase {
        STARTING("starting"),
        READY("ready"),
        DRAINING("draining");

        private final String label;

        Phase(final String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }
}
