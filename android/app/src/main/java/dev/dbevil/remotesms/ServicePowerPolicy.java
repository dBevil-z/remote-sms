package dev.dbevil.remotesms;

final class ServicePowerPolicy {
    static final long POLL_INTERVAL_MS = 10 * 60_000L;
    static final long WATCHDOG_INTERVAL_MS = 10 * 60_000L;
    static final long FRP_CHECK_INTERVAL_MS = 5 * 60_000L;
    static final long TUNNEL_CHECK_MS = 2 * 60_000L;
    static final long TUNNEL_RECHECK_MS = 30_000L;
    static final long TUNNEL_WAKE_LOCK_TIMEOUT_MS = 2 * 60_000L;
    static final long WATCHDOG_WAKE_LOCK_TIMEOUT_MS = 2 * 60_000L;
    static final long CONTINUOUS_TUNNEL_WAKE_LOCK_TIMEOUT_MS = 12 * 60_000L;

    private ServicePowerPolicy() {
    }
}
