package dev.nanonative.railix.mesh;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** An authenticated peer's advertised readiness and capacity. */
public record PeerStatus(UUID incarnationId, Phase phase, PeerEndpoint advertisedEndpoint,
                         int flowCapacity, int availableFlowSlots, Optional<String> offloadFlow) {
    public PeerStatus {
        Objects.requireNonNull(incarnationId, "incarnationId");
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(advertisedEndpoint, "advertisedEndpoint");
        Objects.requireNonNull(offloadFlow, "offloadFlow");
        if (flowCapacity < 1 || availableFlowSlots < 0 || availableFlowSlots > flowCapacity) {
            throw new IllegalArgumentException("A peer needs positive Flow capacity and available slots within that capacity.");
        }
    }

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
