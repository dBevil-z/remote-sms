package dev.dbevil.remotesms;

import org.junit.Test;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import javax.mail.AuthenticationFailedException;
import javax.mail.MessagingException;
import javax.net.ssl.SSLHandshakeException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class EmailRetryPolicyTest {
    @Test
    public void retryDelayBacksOffButKeepsMessagesQueued() {
        assertEquals(0L, EmailRetryPolicy.nextDelayMs(0));
        assertEquals(10_000L, EmailRetryPolicy.nextDelayMs(1));
        assertEquals(60_000L, EmailRetryPolicy.nextDelayMs(2));
        assertEquals(5 * 60_000L, EmailRetryPolicy.nextDelayMs(3));
        assertEquals(15 * 60_000L, EmailRetryPolicy.nextDelayMs(4));
        assertEquals(60 * 60_000L, EmailRetryPolicy.nextDelayMs(20));
    }

    @Test
    public void onlyNetworkErrorsCanBypassBackoff() {
        assertTrue(EmailRetryPolicy.isNetworkFailure(new UnknownHostException()));
        assertTrue(EmailRetryPolicy.isNetworkFailure(
                new MessagingException("connection failed", new SocketTimeoutException())));
        assertFalse(EmailRetryPolicy.isNetworkFailure(new AuthenticationFailedException()));
        assertFalse(EmailRetryPolicy.isNetworkFailure(new SSLHandshakeException("certificate rejected")));
    }

    @Test
    public void networkRecoveryOnlyExpeditesFailuresBeforeThatEvent() {
        assertTrue(EmailRetryPolicy.isDue(0, 0, 0, 100));
        assertTrue(EmailRetryPolicy.isDue(100, 0, 0, 100));
        assertFalse(EmailRetryPolicy.isDue(200, 0, 90, 100));
        assertTrue(EmailRetryPolicy.isDue(200, 80, 90, 100));
        assertFalse(EmailRetryPolicy.isDue(200, 90, 90, 100));
        assertFalse(EmailRetryPolicy.isDue(200, 95, 90, 100));
    }

    @Test
    public void lowBatteryAlertOnlyFiresOnceUntilRecovery() {
        assertTrue(EmailRetryPolicy.shouldSendLowBatteryAlert(19, false, false));
        assertFalse(EmailRetryPolicy.shouldSendLowBatteryAlert(19, false, true));
        assertFalse(EmailRetryPolicy.shouldSendLowBatteryAlert(20, false, false));
        assertFalse(EmailRetryPolicy.shouldSendLowBatteryAlert(10, true, false));
        assertTrue(EmailRetryPolicy.shouldResetLowBatteryAlert(25, false));
        assertTrue(EmailRetryPolicy.shouldResetLowBatteryAlert(18, true));
        assertFalse(EmailRetryPolicy.shouldResetLowBatteryAlert(19, false));
    }
}
