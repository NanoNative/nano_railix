package dev.nanonative.railix.mesh.peer;

import dev.nanonative.railix.core.value.RailixJson;
import dev.nanonative.railix.core.value.RailixValue;
import dev.nanonative.railix.mesh.MeshErrors;
import dev.nanonative.railix.mesh.MeshUtil;
import dev.nanonative.railix.mesh.PeerEndpoint;
import dev.nanonative.railix.mesh.PeerStatus;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

final class PeerProtocol {
    static final int MAX_NODES = 65_536;
    static final String HEARTBEAT_TYPE = "heartbeat";
    private static final String HELLO_TYPE = "hello.v1";
    private static final Set<String> HELLO_FIELDS = Set.of(
            "type", "logicalBuildId", "meshId", "replicaId", "incarnationId");
    private static final Set<String> STATE_FIELDS = Set.of(
            "type", "status", "advertisedEndpoint", "availableFlowSlots", "peerHints", "offloadFlow");
    private static final Set<String> HEARTBEAT_FIELDS = Set.of("type", "status", "availableFlowSlots");
    private static final RailixValue.ArrayValue NO_PEER_HINTS = RailixValue.array(List.of());
    private static final Map<String, PeerStatus.Phase> PEER_PHASES = Map.of(
            PeerStatus.Phase.STARTING.label(), PeerStatus.Phase.STARTING,
            PeerStatus.Phase.READY.label(), PeerStatus.Phase.READY,
            PeerStatus.Phase.DRAINING.label(), PeerStatus.Phase.DRAINING);
    private static final BigDecimal MAX_INTEGER = BigDecimal.valueOf(Integer.MAX_VALUE);
    private static final int LIMIT = PeerFrames.MAX_CONTROL_BODY_BYTES;

    private PeerProtocol() {
    }

    static byte[] hello(final String build, final UUID mesh, final UUID replica, final UUID incarnation) {
        return encode(RailixValue.object(Map.of(
                "type", RailixValue.string(HELLO_TYPE),
                "logicalBuildId", RailixValue.string(build),
                "meshId", RailixValue.string(mesh.toString()),
                "replicaId", RailixValue.string(replica.toString()),
                "incarnationId", RailixValue.string(incarnation.toString()))));
    }

    static Optional<String> rejectHello(final RailixValue.ObjectValue hello, final String build, final UUID mesh,
                                        final UUID peer, final UUID local) {
        final Map<String, RailixValue> fields = hello.values();
        if (!fields.keySet().equals(HELLO_FIELDS)
                || !HELLO_TYPE.equals(text(fields.get("type")))
                || !MeshUtil.isCanonicalUuid(text(fields.get("incarnationId")))) {
            return Optional.of(MeshErrors.INVALID_HELLO);
        }
        if (peer.equals(local) || !peer.toString().equals(text(fields.get("replicaId")))
                || !mesh.toString().equals(text(fields.get("meshId")))) {
            return Optional.of(MeshErrors.IDENTITY_MISMATCH);
        }
        if (!build.equals(text(fields.get("logicalBuildId")))) {
            return Optional.of(MeshErrors.BUILD_MISMATCH);
        }
        return Optional.empty();
    }

    static byte[] state(final PeerEndpoint advertised, final int flowCapacity, final String status,
                        final RailixValue offloadFlow) {
        return encode(RailixValue.object(Map.of(
                "type", RailixValue.string("state"),
                "status", RailixValue.string(status),
                "advertisedEndpoint", advertised.value(),
                "availableFlowSlots", RailixValue.number(flowCapacity), "offloadFlow", offloadFlow,
                "peerHints", NO_PEER_HINTS
        )));
    }

    static byte[] refusal(final String id, final String reason) {
        return encode(RailixValue.object(Map.of("type", RailixValue.string("refused"),
                "id", RailixValue.string(id), "reason", RailixValue.string(reason))));
    }

    static byte[] heartbeat(final String status, final int availableFlowSlots) {
        return encode(RailixValue.object(Map.of(
                "type", RailixValue.string(HEARTBEAT_TYPE),
                "status", RailixValue.string(status),
                "availableFlowSlots", RailixValue.number(availableFlowSlots))));
    }

    static boolean validState(final RailixValue.ObjectValue state) {
        final Map<String, RailixValue> fields = state.values();
        return fields.keySet().equals(STATE_FIELDS)
                && "state".equals(text(fields.get("type")))
                && PEER_PHASES.containsKey(text(fields.get("status")))
                && PeerEndpoint.isValid(fields.get("advertisedEndpoint"))
                && fields.get("availableFlowSlots") instanceof RailixValue.NumberValue slots
                && isNonNegativeInt(slots)
                && (fields.get("offloadFlow") instanceof RailixValue.NullValue
                        || MeshUtil.isFlowId(text(fields.get("offloadFlow"))))
                && NO_PEER_HINTS.equals(fields.get("peerHints"));
    }

    /** Converts a validated state frame for publication outside the wire protocol. */
    static PeerStatus peerStatus(final UUID incarnationId, final RailixValue.ObjectValue state) {
        final Map<String, RailixValue> fields = state.values();
        final RailixValue.NumberValue slots = (RailixValue.NumberValue) fields.get("availableFlowSlots");
        final Optional<String> flow = fields.get("offloadFlow") instanceof RailixValue.StringValue name
                ? Optional.of(name.value()) : Optional.empty();
        return new PeerStatus(incarnationId, PEER_PHASES.get(text(fields.get("status"))),
                PeerEndpoint.read(fields.get("advertisedEndpoint")).orElseThrow(), slots.value().intValue(), flow);
    }

    static Optional<PeerStatus> applyHeartbeat(final RailixValue.ObjectValue heartbeat, final PeerStatus previous) {
        final Map<String, RailixValue> fields = heartbeat.values();
        final PeerStatus.Phase phase = PEER_PHASES.get(text(fields.get("status")));
        if (!fields.keySet().equals(HEARTBEAT_FIELDS)
                || !HEARTBEAT_TYPE.equals(text(fields.get("type")))
                || phase == null
                || !(fields.get("availableFlowSlots") instanceof RailixValue.NumberValue slots)
                || !isNonNegativeInt(slots)) {
            return Optional.empty();
        }
        final int available = slots.value().intValue();
        if (phase == previous.phase() && available == previous.availableFlowSlots()) {
            return Optional.of(previous);
        }
        return Optional.of(new PeerStatus(previous.incarnationId(), phase, previous.advertisedEndpoint(),
                available, previous.offloadFlow()));
    }

    static Optional<RailixValue.ObjectValue> read(final PeerChannel channel) throws IOException, InterruptedException {
        final FrameRead frame = channel.read(LIMIT, byte[]::new);
        return frame instanceof FrameBody body ? decode(body) : Optional.empty();
    }

    static Optional<RailixValue.ObjectValue> decode(final FrameBody body) throws IOException {
        if (parse(body) instanceof RailixJson.Parsed parsed
                && parsed.value() instanceof RailixValue.ObjectValue object) {
            return Optional.of(object);
        }
        return Optional.empty();
    }

    static RailixJson.Result parse(final FrameBody body) throws IOException {
        final String document = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body.bytes())).toString();
        return RailixJson.parseDocument(document, MAX_NODES);
    }

    private static byte[] encode(final RailixValue.ObjectValue frame) {
        return RailixJson.write(frame).getBytes(StandardCharsets.UTF_8);
    }

    static void write(final PeerChannel channel, final byte[] body) throws IOException, InterruptedException {
        if (!channel.write(body, LIMIT)) {
            throw new IOException(MeshErrors.CONTROL_FRAME_TOO_LARGE);
        }
    }

    static String text(final RailixValue value) {
        return value instanceof RailixValue.StringValue string ? string.value() : "";
    }

    static boolean isNonNegativeInt(final RailixValue.NumberValue number) {
        final BigDecimal decimal = number.value();
        return decimal.signum() >= 0
                && decimal.compareTo(MAX_INTEGER) <= 0
                && decimal.stripTrailingZeros().scale() <= 0;
    }
}
