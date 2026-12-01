package dev.nanonative.railix.mesh;

import java.net.Inet6Address;
import java.net.InetAddress;

/** Validates and parses text used in mesh configuration and peer messages. */
public final class MeshUtil {
    /** Number of digits in an admission budget on the wire. */
    public static final int ADMISSION_BUDGET_DIGITS = 10;

    private MeshUtil() {
    }

    /**
     * @param text the identifier text
     * @return whether the text is a UUID in lowercase, hyphenated form
     */
    public static boolean isCanonicalUuid(final String text) {
        if (text.length() != 36) {
            return false;
        }
        for (int index = 0; index < text.length(); index++) {
            final char character = text.charAt(index);
            final boolean valid = switch (index) {
                case 8, 13, 18, 23 -> character == '-';
                default -> isAsciiDigit(character) || (character >= 'a' && character <= 'f');
            };
            if (!valid) {
                return false;
            }
        }
        return true;
    }

    /**
     * @param id the advertised Flow ID text
     * @return whether the ID has 1–64 ASCII characters, starts with a lowercase letter, and uses only lowercase
     * letters, digits, or hyphens
     */
    public static boolean isFlowId(final String id) {
        if (id.isEmpty() || id.length() > 64 || !isLowercaseLetter(id.charAt(0))) {
            return false;
        }
        for (int index = 1; index < id.length(); index++) {
            final char character = id.charAt(index);
            if (!isLowercaseLetter(character) && !isAsciiDigit(character) && character != '-') {
                return false;
            }
        }
        return true;
    }

    static boolean hasDottedIpv4Format(final String host) {
        int dots = 0;
        boolean hasDigit = false;
        for (int index = 0; index < host.length(); index++) {
            final char character = host.charAt(index);
            if (isAsciiDigit(character)) {
                hasDigit = true;
            } else if (character == '.' && hasDigit && dots < 3) {
                dots++;
                hasDigit = false;
            } else {
                return false;
            }
        }
        return hasDigit && dots == 3;
    }

    static boolean isIpv6Literal(final String host) {
        final String text = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        final int zone = text.indexOf('%');
        final int addressEnd = zone < 0 ? text.length() : zone;
        if (addressEnd == 0) {
            return false;
        }
        for (int index = 0; index < addressEnd; index++) {
            final char character = text.charAt(index);
            final boolean hex = isAsciiDigit(character) || (character >= 'a' && character <= 'f')
                    || (character >= 'A' && character <= 'F');
            if (!hex && character != ':' && character != '.') {
                return false;
            }
        }
        // A zone can name an interface that exists only on the remote host.
        if (zone >= 0 && !isIpv6Zone(text, zone + 1)) {
            return false;
        }
        try {
            final InetAddress address = Inet6Address.ofLiteral(zone < 0 ? text : text.substring(0, zone));
            return zone < 0 || address instanceof Inet6Address;
        } catch (final IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean isIpv6Zone(final String text, final int start) {
        if (start == text.length()) {
            return false;
        }
        for (int index = start; index < text.length(); index++) {
            final char character = text.charAt(index);
            final boolean alphanumeric = isAsciiDigit(character) || isLowercaseLetter(character)
                    || (character >= 'A' && character <= 'Z');
            if (!alphanumeric && character != '_' && character != '.' && character != '-') {
                return false;
            }
        }
        return true;
    }

    /**
     * @param text the fixed-width admission budget from a peer invocation
     * @return the number represented by ten ASCII digits, or -1 for invalid text
     */
    public static long parseAdmissionBudget(final String text) {
        if (text.length() != ADMISSION_BUDGET_DIGITS) {
            return -1;
        }
        long nanos = 0;
        for (int index = 0; index < text.length(); index++) {
            final char character = text.charAt(index);
            if (!isAsciiDigit(character)) {
                return -1;
            }
            nanos = nanos * 10 + (character - '0');
        }
        return nanos;
    }

    private static boolean isAsciiDigit(final char character) {
        return character >= '0' && character <= '9';
    }

    private static boolean isLowercaseLetter(final char character) {
        return character >= 'a' && character <= 'z';
    }
}
