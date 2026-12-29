package dev.dbevil.remotesms;

import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import javax.mail.AuthenticationFailedException;
import javax.net.ssl.SSLException;

final class EmailRetryPolicy {
    private static final long MINUTE_MS = 60_000L;
    private static final long MAX_DELAY_MS = 60 * MINUTE_MS;
    private static final int LOW_BATTERY_THRESHOLD = 20;
    private static final int LOW_BATTERY_RESET_LEVEL = 25;

    private EmailRetryPolicy() {
    }

    static long nextDelayMs(int attempts) {
        if (attempts <= 0) return 0L;
        if (attempts == 1) return 10_000L;
        if (attempts == 2) return MINUTE_MS;
        if (attempts == 3) return 5 * MINUTE_MS;
        if (attempts == 4) return 15 * MINUTE_MS;
        return MAX_DELAY_MS;
    }

    static boolean isNetworkFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof AuthenticationFailedException || cause instanceof SSLException) return false;
            if (cause instanceof UnknownHostException || cause instanceof SocketException
                    || cause instanceof SocketTimeoutException) return true;
        }
        return false;
    }

    static boolean isDue(long nextAttemptAt, long networkFailureAt, long networkRestoredAt, long now) {
        return nextAttemptAt <= now || (networkFailureAt > 0 && networkFailureAt < networkRestoredAt);
    }

    static boolean shouldSendLowBatteryAlert(int level, boolean charging, boolean alertActive) {
        return level >= 0 && level < LOW_BATTERY_THRESHOLD && !charging && !alertActive;
    }

    static boolean shouldResetLowBatteryAlert(int level, boolean charging) {
        return charging || level >= LOW_BATTERY_RESET_LEVEL;
    }
}
