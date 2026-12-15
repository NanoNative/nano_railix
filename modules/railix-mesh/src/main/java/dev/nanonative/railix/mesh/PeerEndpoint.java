package dev.nanonative.railix.mesh;

import dev.nanonative.railix.core.value.RailixValue;

import java.math.BigDecimal;
import java.net.IDN;
import java.util.Map;
import java.util.Optional;

/** A validated endpoint shared by deployment configuration and peer state messages. */
public final class PeerEndpoint {
    private static final int MAX_HOST_LENGTH = 253;
    private static final int MIN_PORT = 1;
    private static final int MAX_PORT = 65535;
    private final String host;
    private final int port;

    /**
     * @param host a DNS name or IP literal
     * @param port the TCP port
     * @throws IllegalArgumentException if the host is invalid or the port is outside 1–65535
     */
    public PeerEndpoint(final String host, final int port) {
        this.host = normalizeHost(host);
        if (this.host.isEmpty() || port < MIN_PORT || port > MAX_PORT) {
            throw new IllegalArgumentException(MeshErrors.INVALID_ENDPOINT);
        }
        this.port = port;
    }

    private PeerEndpoint(final String normalizedHost, final BigDecimal validatedPort) {
        this.host = normalizedHost;
        this.port = validatedPort.intValue();
    }

    /**
     * @param value an endpoint object with host and port fields
     * @return the parsed endpoint, or empty when the value is missing or invalid
     */
    public static Optional<PeerEndpoint> read(final RailixValue value) {
        if (!(value instanceof RailixValue.ObjectValue endpoint) || endpoint.values().size() != 2
                || !(endpoint.values().get("host") instanceof RailixValue.StringValue name)
                || !(endpoint.values().get("port") instanceof RailixValue.NumberValue port)
                || !MeshUtil.isIntegerInRange(port.value(), MIN_PORT, MAX_PORT)) {
            return Optional.empty();
        }
        final String host = normalizeHost(name.value());
        return host.isEmpty() ? Optional.empty() : Optional.of(new PeerEndpoint(host, port.value()));
    }

    /** @return the normalized host */
    public String host() {
        return host;
    }

    /** @return the TCP port */
    public int port() {
        return port;
    }

    /** @return the host and port as an object for a peer state message */
    public RailixValue.ObjectValue value() {
        return RailixValue.object(Map.of("host", RailixValue.string(host), "port", RailixValue.number(port)));
    }

    @Override
    public boolean equals(final Object other) {
        return other instanceof PeerEndpoint endpoint && port == endpoint.port && host.equals(endpoint.host);
    }

    @Override
    public int hashCode() {
        return (31 * host.hashCode()) + port;
    }

    @Override
    public String toString() {
        return "PeerEndpoint[host=" + host + ", port=" + port + "]";
    }

    private static String normalizeHost(final String host) {
        if (host == null || host.isEmpty() || host.length() > MAX_HOST_LENGTH) {
            return "";
        }
        if (host.indexOf(':') >= 0) {
            return MeshUtil.isIpv6Literal(host) ? host : "";
        }
        if (host.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            return "";
        }
        try {
            final String name = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES);
            if (name.equals(".") || name.length() > MAX_HOST_LENGTH) {
                return "";
            }
            return MeshUtil.fitsIpv4Limits(name) ? name : "";
        } catch (final IllegalArgumentException invalid) {
            return "";
        }
    }
}
