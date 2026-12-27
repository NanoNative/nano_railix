package dev.nanonative.railix.mesh;

/**
 * Availability advertised by the local replica to its peers.
 * @param phase current readiness of the local replica
 * @param availableFlowSlots number of Flow executions it can currently accept
 */
public record ReplicaAvailability(PeerStatus.Phase phase, int availableFlowSlots) {}
