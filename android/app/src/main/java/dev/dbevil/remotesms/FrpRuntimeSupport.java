package dev.dbevil.remotesms;

import java.util.Locale;

final class FrpRuntimeSupport {
    private static final long BASE_RETRY_DELAY_MS = 5_000L;
    private static final long MAX_RETRY_DELAY_MS = 60_000L;
    private static final long TRANSIENT_LOG_INTERVAL_MS = 5 * 60_000L;

    private FrpRuntimeSupport() {
    }

    static String toml(String serverAddr, int serverPort, int remotePort, String authToken,
                       String dnsServer, String proxyName, int localPort) {
        StringBuilder text = new StringBuilder();
        appendString(text, "serverAddr", serverAddr);
        appendInt(text, "serverPort", serverPort);
        text.append("loginFailExit = false\n");
        if (!clean(dnsServer).isEmpty()) appendString(text, "dnsServer", dnsServer);
        appendString(text, "log.to", "console");
        appendString(text, "log.level", "info");
        text.append("log.disablePrintColor = true\n");
        if (!clean(authToken).isEmpty()) {
            appendString(text, "auth.method", "token");
            appendString(text, "auth.token", authToken);
        }
        text.append('\n');
        text.append("[[proxies]]\n");
        appendString(text, "name", proxyName);
        appendString(text, "type", "tcp");
        appendString(text, "localIP", "127.0.0.1");
        appendInt(text, "localPort", localPort);
        appendInt(text, "remotePort", remotePort);
        return text.toString();
    }

    static boolean isTransientNetworkError(String line) {
        String lower = clean(line).toLowerCase(Locale.US);
        return lower.contains("network is unreachable")
                || lower.contains("no route to host")
                || isDnsError(lower)
                || lower.contains("connection refused")
                || lower.contains("connection reset")
                || lower.contains("unexpected end of stream")
                || lower.contains("i/o timeout")
                || lower.contains("timed out")
                || lower.contains("timeout");
    }

    static long retryDelayMs(int failureCount) {
        int exponent = Math.max(0, Math.min(failureCount, 4));
        return Math.min(MAX_RETRY_DELAY_MS, BASE_RETRY_DELAY_MS << exponent);
    }

    static boolean shouldRestartForNetwork(String activeDns, String currentDns, boolean networkAvailable,
                                           boolean networkChanged) {
        return networkAvailable && (networkChanged
                || (!clean(currentDns).isEmpty() && !clean(currentDns).equals(clean(activeDns))));
    }

    static boolean shouldRecoverPublicFailure(int failures, long sinceStartOrConnectMs, long sinceRecoveryMs) {
        return failures >= 2 && sinceStartOrConnectMs >= 10_000L && sinceRecoveryMs >= 60_000L;
    }

    static boolean isDnsError(String error) {
        String lower = clean(error).toLowerCase(Locale.US);
        return lower.contains("unknownhostexception")
                || lower.contains("no such host")
                || lower.contains("temporary failure in name resolution")
                || lower.contains("unable to resolve host")
                || lower.contains("lookup ");
    }

    static String nextDnsAfterFailure(String currentDns, String systemDns, String[] fallbackDnsServers) {
        String current = clean(currentDns);
        String system = clean(systemDns);
        String[] candidates = fallbackDnsServers == null ? new String[0] : fallbackDnsServers;
        if (current.isEmpty() || current.equals(system)) {
            for (String candidate : candidates) {
                String dns = clean(candidate);
                if (!dns.isEmpty() && !dns.equals(current)) return dns;
            }
            return "";
        }
        for (int i = 0; i < candidates.length; i++) {
            if (current.equals(clean(candidates[i]))) {
                for (int next = i + 1; next < candidates.length; next++) {
                    String dns = clean(candidates[next]);
                    if (!dns.isEmpty() && !dns.equals(current)) return dns;
                }
                return system.equals(current) ? "" : system;
            }
        }
        return system.isEmpty() || system.equals(current) ? "" : system;
    }

    static boolean isRecoverablePublicCheckError(String error) {
        String lower = clean(error).toLowerCase(Locale.US);
        if (lower.startsWith("http ") || lower.startsWith("ssl")) return false;
        return isTransientNetworkError(lower)
                || lower.contains("connectexception")
                || lower.contains("failed to connect")
                || lower.startsWith("socketexception")
                || lower.startsWith("noroutetohostexception")
                || lower.startsWith("eofexception");
    }

    static boolean isProcessAlive(Process process) {
        if (process == null) return false;
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException running) {
            return true;
        }
    }

    static boolean shouldLogTransient(String errorKey, String lastErrorKey, long lastLoggedAt, long now) {
        String current = clean(errorKey);
        if (current.isEmpty()) return true;
        return !current.equals(clean(lastErrorKey))
                || lastLoggedAt <= 0
                || now - lastLoggedAt >= TRANSIENT_LOG_INTERVAL_MS;
    }

    static String transientErrorKey(String line) {
        String lower = clean(line).toLowerCase(Locale.US);
        if (lower.contains("network is unreachable") || lower.contains("no route to host")) {
            return "network-unreachable";
        }
        if (isDnsError(lower)) return "dns-resolution";
        if (lower.contains("connection refused")) return "connection-refused";
        if (lower.contains("connection reset")) return "connection-reset";
        if (lower.contains("i/o timeout") || lower.contains("timed out") || lower.contains("timeout")) {
            return "timeout";
        }
        return lower;
    }

    private static void appendString(StringBuilder text, String key, String value) {
        text.append(key).append(" = \"").append(escapeToml(value)).append("\"\n");
    }

    private static void appendInt(StringBuilder text, String key, int value) {
        text.append(key).append(" = ").append(value).append('\n');
    }

    private static String escapeToml(String value) {
        return (value == null ? "" : value)
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }
}
