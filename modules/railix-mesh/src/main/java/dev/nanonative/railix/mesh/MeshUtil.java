package dev.nanonative.railix.mesh;

import java.math.BigDecimal;
import java.net.Inet6Address;
import java.net.InetAddress;

/** Validates and parses values used in mesh configuration and peer messages. */
public final class MeshUtil {
    /** Length of a canonical UUID. */
    public static final int UUID_TEXT_LENGTH = 36;
    /** Number of digits in an admission budget on the wire. */
    public static final int ADMISSION_BUDGET_DIGITS = 10;

    private MeshUtil() {
    }

    /**
     * @param value decimal to check
     * @param lower inclusive lower bound
     * @param upper inclusive upper bound
     * @return whether the value is a whole number within those bounds
     */
    public static boolean isIntegerInRange(final BigDecimal value, final int lower, final int upper) {
        return value.compareTo(BigDecimal.valueOf(lower)) >= 0
                && value.compareTo(BigDecimal.valueOf(upper)) <= 0
                && value.stripTrailingZeros().scale() <= 0;
    }

    /**
     * @param text the identifier text
     * @return whether the text is a UUID in lowercase, hyphenated form
     */
    public static boolean isCanonicalUuid(final String text) {
        if (text.length() != UUID_TEXT_LENGTH) {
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

    /**
     * @param host an ASCII host name that has already passed endpoint length and DNS syntax checks
     * @return whether a four-part decimal name fits the IPv4 limits, or true for other DNS names
     */
    public static boolean fitsIpv4Limits(final String host) {
        int dots = 0;
        int octet = 0;
        boolean partHasDigit = false;
        // The JDK accepts leading zeroes in decimal octets within a 15-character literal.
        boolean withinLimits = host.length() <= 15;
        for (int index = 0; index < host.length(); index++) {
            final char character = host.charAt(index);
            if (isAsciiDigit(character)) {
                partHasDigit = true;
                if (withinLimits) {
                    octet = octet * 10 + (character - '0');
                    withinLimits = octet <= 255;
                }
            } else if (character == '.' && partHasDigit && dots < 3) {
                dots++;
                octet = 0;
                partHasDigit = false;
            } else {
                return true;
            }
        }
        final boolean dottedIpv4 = dots == 3 && partHasDigit;
        return !dottedIpv4 || withinLimits;
    }

    static boolean isIpv6Literal(final String host) {
        final String literal = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1) : host;
        int addressEnd = 0;
        while (addressEnd < literal.length()) {
            final char character = literal.charAt(addressEnd);
            if (character == '%') {
                break;
            }
            if (character >= 0x7f || character == '[' || character == ']') {
                return false;
            }
            addressEnd++;
        }
        final boolean hasZone = addressEnd < literal.length();
        // A zone can name an interface that exists only on the remote host.
        if (addressEnd == 0 || (hasZone && !isIpv6Zone(literal, addressEnd + 1))) {
            return false;
        }
        try {
            final InetAddress parsed = Inet6Address.ofLiteral(literal.substring(0, addressEnd));
            // The above returns an IPv4 address for an IPv4-mapped literal, which cannot carry a zone.
            return !hasZone || parsed instanceof Inet6Address;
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
