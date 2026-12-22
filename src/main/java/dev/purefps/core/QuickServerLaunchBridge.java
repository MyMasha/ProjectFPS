package dev.purefps.core;

import java.io.ByteArrayInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pont de connexion rapide aux serveurs depuis le launcher autonome MashClient :
 * Consomme le fichier éphémère {@code config/.purefps_quick_server} une seule fois à l'ouverture du menu principal.
 */
public final class QuickServerLaunchBridge {

    public static final String QUICK_SERVER_FILE_NAME = ".purefps_quick_server";
    private static final long EXPIRY_MS = 180_000L;
    private static final long MAX_FUTURE_SKEW_MS = 5_000L;
    private static final int MAX_BRIDGE_FILE_BYTES = 4096;
    private static final int MAX_HOSTNAME_LENGTH = 253;
    private static final int MAX_LABEL_LENGTH = 63;
    private static final AtomicBoolean CONSUMED_THIS_SESSION = new AtomicBoolean(false);

    public static final class TargetServer {
        public final String name;
        public final String hostPort;

        public TargetServer(String name, String hostPort) {
            this.name = name;
            this.hostPort = hostPort;
        }
    }

    private QuickServerLaunchBridge() {
    }

    public static void resetForTest() {
        CONSUMED_THIS_SESSION.set(false);
    }

    public static boolean isValidServerHostPort(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > MAX_HOSTNAME_LENGTH + 6) {
            return false;
        }
        // Rejette immédiatement espaces, caractères de contrôle et délimiteurs interdits
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == '@' || c == '/' || c == '\\') {
                return false;
            }
        }

        // Format IPv6 entre crochets : [ipv6] ou [ipv6]:port
        if (raw.charAt(0) == '[') {
            int close = raw.indexOf(']');
            if (close <= 1) {
                return false;
            }
            String ipv6 = raw.substring(1, close);
            if (!isValidIpv6Literal(ipv6)) {
                return false;
            }
            if (close == raw.length() - 1) {
                return true;
            }
            if (raw.charAt(close + 1) != ':') {
                return false;
            }
            return isValidPort(raw.substring(close + 2));
        }

        if (raw.indexOf('[') >= 0 || raw.indexOf(']') >= 0) {
            return false;
        }

        String host;
        int colon = raw.indexOf(':');
        if (colon >= 0) {
            // Rejette plus d'un ':' hors IPv6 bracketé (ex: a:b:c ou IPv6 nu)
            if (raw.indexOf(':', colon + 1) >= 0) {
                return false;
            }
            host = raw.substring(0, colon);
            String portPart = raw.substring(colon + 1);
            if (host.isEmpty() || !isValidPort(portPart)) {
                return false;
            }
        } else {
            host = raw;
        }

        return isValidHostNameOrIpv4(host);
    }

    private static boolean isValidPort(String portStr) {
        if (portStr == null) {
            return false;
        }
        int len = portStr.length();
        if (len == 0 || len > 5) {
            return false;
        }
        if (portStr.charAt(0) == '0') {
            return false;
        }
        int port = 0;
        for (int i = 0; i < len; i++) {
            char c = portStr.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            port = port * 10 + (c - '0');
        }
        return port >= 1 && port <= 65535;
    }

    private static boolean isValidHostNameOrIpv4(String host) {
        int len = host.length();
        if (len == 0 || len > MAX_HOSTNAME_LENGTH) {
            return false;
        }
        if (host.charAt(0) == '.' || host.charAt(len - 1) == '.') {
            return false;
        }

        int labelStart = 0;
        int labelCount = 0;
        boolean allNumericLabels = true;

        for (int i = 0; i <= len; i++) {
            if (i == len || host.charAt(i) == '.') {
                int labelLen = i - labelStart;
                if (labelLen == 0 || labelLen > MAX_LABEL_LENGTH) {
                    return false;
                }
                char first = host.charAt(labelStart);
                char last = host.charAt(i - 1);
                if (first == '-' || last == '-') {
                    return false;
                }
                for (int j = labelStart; j < i; j++) {
                    char c = host.charAt(j);
                    boolean isDigit = (c >= '0' && c <= '9');
                    boolean isAlpha = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
                    if (!isDigit && !isAlpha && c != '-') {
                        return false;
                    }
                    if (!isDigit) {
                        allNumericLabels = false;
                    }
                }
                labelCount++;
                labelStart = i + 1;
            }
        }

        if (allNumericLabels) {
            return labelCount == 4 && isValidIpv4(host);
        }
        return true;
    }

    private static boolean isValidIpv4(String ip) {
        int len = ip.length();
        if (len < 7 || len > 15) {
            return false;
        }
        int octets = 0;
        int start = 0;
        for (int i = 0; i <= len; i++) {
            if (i == len || ip.charAt(i) == '.') {
                int segLen = i - start;
                if (segLen == 0 || segLen > 3) {
                    return false;
                }
                if (segLen > 1 && ip.charAt(start) == '0') {
                    return false;
                }
                int val = 0;
                for (int j = start; j < i; j++) {
                    char c = ip.charAt(j);
                    if (c < '0' || c > '9') {
                        return false;
                    }
                    val = val * 10 + (c - '0');
                }
                if (val > 255) {
                    return false;
                }
                octets++;
                start = i + 1;
            }
        }
        return octets == 4;
    }

    private static boolean isValidIpv6Literal(String ip) {
        int len = ip.length();
        if (len < 2 || len > 45 || ip.indexOf(':') < 0 || ip.indexOf(":::") >= 0) {
            return false;
        }
        if ((ip.charAt(0) == ':' && ip.charAt(1) != ':')
                || (ip.charAt(len - 1) == ':' && ip.charAt(len - 2) != ':')) {
            return false;
        }
        int doubleColon = ip.indexOf("::");
        if (doubleColon >= 0) {
            if (ip.indexOf("::", doubleColon + 2) >= 0) {
                return false;
            }
            int leftGroups = countIpv6SideGroups(ip.substring(0, doubleColon), false);
            if (leftGroups < 0) {
                return false;
            }
            int rightGroups = countIpv6SideGroups(ip.substring(doubleColon + 2), true);
            if (rightGroups < 0) {
                return false;
            }
            return leftGroups + rightGroups < 8;
        }
        return countIpv6SideGroups(ip, true) == 8;
    }

    private static int countIpv6SideGroups(String part, boolean allowTrailingIpv4) {
        if (part.isEmpty()) {
            return 0;
        }
        int len = part.length();
        int groups = 0;
        int start = 0;
        for (int i = 0; i <= len; i++) {
            if (i == len || part.charAt(i) == ':') {
                int segLen = i - start;
                if (segLen == 0) {
                    return -1;
                }
                String seg = part.substring(start, i);
                if (seg.indexOf('.') >= 0) {
                    if (!allowTrailingIpv4 || i != len || !isValidIpv4(seg)) {
                        return -1;
                    }
                    groups += 2;
                } else {
                    if (segLen > 4) {
                        return -1;
                    }
                    for (int j = 0; j < segLen; j++) {
                        char c = seg.charAt(j);
                        boolean hex = (c >= '0' && c <= '9')
                                || (c >= 'a' && c <= 'f')
                                || (c >= 'A' && c <= 'F');
                        if (!hex) {
                            return -1;
                        }
                    }
                    groups++;
                }
                start = i + 1;
            }
        }
        return groups;
    }

    public static TargetServer consumePendingServer(File mcDataDir, long nowMs) {
        if (mcDataDir == null || !CONSUMED_THIS_SESSION.compareAndSet(false, true)) {
            return null;
        }

        File file = new File(new File(mcDataDir, "config"), QUICK_SERVER_FILE_NAME);
        if (!file.isFile()) {
            return null;
        }

        TargetServer parsed = null;
        if (PureFPSIo.isFreshBridgeFile(file, nowMs, MAX_FUTURE_SKEW_MS, EXPIRY_MS, MAX_BRIDGE_FILE_BYTES)) {
            parsed = readTargetServer(file);
        }
        PureFPSIo.deleteQuietly(file);
        return parsed;
    }

    public static TargetServer readTargetServer(File file) {
        if (file == null || !file.isFile()) {
            return null;
        }
        Path path;
        try {
            path = file.toPath();
            if (!PureFPSIo.isSafeRegularFile(path)) {
                return null;
            }
        } catch (Exception | LinkageError ignored) {
            return null;
        }
        long len = file.length();
        if (len <= 0L || len > MAX_BRIDGE_FILE_BYTES) {
            return null;
        }
        try {
            byte[] raw;
            try (InputStream in = Files.newInputStream(path)) {
                raw = PureFPSIo.readAllBytesBounded(in, MAX_BRIDGE_FILE_BYTES);
            }
            if (raw == null || raw.length == 0) {
                return null;
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new ByteArrayInputStream(raw), StandardCharsets.UTF_8))) {
                String hostLine = reader.readLine();
                String nameLine = reader.readLine();
                if (hostLine == null) {
                    return null;
                }
                String host = hostLine.trim();
                if (!isValidServerHostPort(host)) {
                    return null;
                }
                String cleanName = sanitizeDisplayName(nameLine);
                String name = !cleanName.isEmpty() ? cleanName : host;
                return new TargetServer(name, host);
            }
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static String sanitizeDisplayName(String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(rawName.length(), 64));
        for (int i = 0; i < rawName.length(); i++) {
            char c = rawName.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                continue;
            }
            sb.append(c);
        }
        String trimmed = sb.toString().trim();
        if (trimmed.length() > 64) {
            return trimmed.substring(0, 64);
        }
        return trimmed;
    }
}
