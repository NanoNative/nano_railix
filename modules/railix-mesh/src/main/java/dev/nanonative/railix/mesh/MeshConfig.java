package dev.nanonative.railix.mesh;

import dev.nanonative.railix.core.value.RailixJson;
import dev.nanonative.railix.core.value.RailixValue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

record MeshConfig(UUID meshId, PeerEndpoint listen, PeerEndpoint advertised, List<PeerEndpoint> bootstrap,
                  int flowCapacity, MeshStore identity, MeshStore trust, Optional<String> offloadFlow) {
    private static final int MAX_BYTES = 64 * 1024;
    private static final Set<String> FIELDS = Set.of("meshId", "listenEndpoint", "advertisedEndpoint",
            "bootstrapEndpoints", "flowCapacity", "identityStore", "trustStore");
    private static final String OFFLOAD_FLOW = "offloadFlow";

    static MeshConfig load(final Path path) throws IOException {
        if (!Files.readAttributes(path, BasicFileAttributes.class).isRegularFile()) {
            throw new IOException(MeshErrors.REGULAR_FILE_REQUIRED + path);
        }
        final byte[] bytes;
        try (InputStream input = Files.newInputStream(path)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) {
            throw new IOException(MeshErrors.CONFIG_TOO_LARGE);
        }
        final RailixJson.Result parsed = RailixJson.parse(
                StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        if (!(parsed instanceof RailixJson.Parsed document)
                || !(document.value() instanceof RailixValue.ObjectValue config)
                || !config.values().keySet().containsAll(FIELDS)
                || config.values().keySet().stream().anyMatch(key -> !FIELDS.contains(key) && !OFFLOAD_FLOW.equals(key))) {
            throw new IOException(MeshErrors.INVALID_CONFIG);
        }
        final Map<String, RailixValue> values = config.values();
        if (!(values.get("meshId") instanceof RailixValue.StringValue id) || !MeshUtil.isCanonicalUuid(id.value())) {
            throw new IOException(MeshErrors.INVALID_MESH_ID);
        }
        final PeerEndpoint listen = PeerEndpoint.read(values.get("listenEndpoint"))
                .orElseThrow(() -> new IOException(MeshErrors.INVALID_LISTEN_ENDPOINT));
        final PeerEndpoint advertised = PeerEndpoint.read(values.get("advertisedEndpoint"))
                .orElseThrow(() -> new IOException(MeshErrors.INVALID_ADVERTISED_ENDPOINT));
        if (!(values.get("bootstrapEndpoints") instanceof RailixValue.ArrayValue seeds)) {
            throw new IOException(MeshErrors.INVALID_BOOTSTRAP_ENDPOINTS);
        }
        final List<Optional<PeerEndpoint>> parsedSeeds = seeds.values().stream()
                .map(PeerEndpoint::read)
                .toList();
        if (parsedSeeds.stream().anyMatch(Optional::isEmpty)) {
            throw new IOException(MeshErrors.INVALID_BOOTSTRAP_ENDPOINT);
        }
        final List<PeerEndpoint> bootstrap = parsedSeeds.stream()
                .flatMap(Optional::stream)
                .distinct()
                .toList();
        if (!(values.get("flowCapacity") instanceof RailixValue.NumberValue capacity)
                || !MeshUtil.isIntegerInRange(capacity.value(), 1, Integer.MAX_VALUE)) {
            throw new IOException(MeshErrors.INVALID_FLOW_CAPACITY);
        }
        final Path directory = path.toAbsolutePath().getParent();
        final MeshStore identity = MeshStore.read(directory, values.get("identityStore"), "identityStore");
        final MeshStore trust = MeshStore.read(directory, values.get("trustStore"), "trustStore");
        final RailixValue offload = values.get(OFFLOAD_FLOW);
        final Optional<String> offloadFlow;
        if (offload == null) {
            offloadFlow = Optional.empty();
        } else if (offload instanceof RailixValue.StringValue trigger && !trigger.value().isBlank()) {
            offloadFlow = Optional.of(trigger.value());
        } else {
            throw new IOException(MeshErrors.INVALID_OFFLOAD_FLOW);
        }
        return new MeshConfig(UUID.fromString(id.value()), listen, advertised, bootstrap, capacity.value().intValue(),
                identity, trust, offloadFlow);
    }
}
