package dev.dbevil.remotesms;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ServicePowerPolicyTest {
    @Test
    public void periodicHealthChecksStayBatteryFriendly() {
        assertEquals(10 * 60_000L, ServicePowerPolicy.WATCHDOG_INTERVAL_MS);
        assertEquals(5 * 60_000L, ServicePowerPolicy.FRP_CHECK_INTERVAL_MS);
        assertEquals(10 * 60_000L, ServicePowerPolicy.POLL_INTERVAL_MS);
        assertTrue(ServicePowerPolicy.WATCHDOG_WAKE_LOCK_TIMEOUT_MS <= 2 * 60_000L);
        assertTrue(ServicePowerPolicy.TUNNEL_WAKE_LOCK_TIMEOUT_MS <= 2 * 60_000L);
    }

    @Test
    public void liveTunnelIsCheckedAndRenewedBeforeTimeout() {
        assertTrue(ServicePowerPolicy.TUNNEL_RECHECK_MS < ServicePowerPolicy.TUNNEL_CHECK_MS);
        assertTrue(ServicePowerPolicy.TUNNEL_CHECK_MS < ServicePowerPolicy.FRP_CHECK_INTERVAL_MS);
        assertTrue(ServicePowerPolicy.TUNNEL_WAKE_LOCK_TIMEOUT_MS < ServicePowerPolicy.POLL_INTERVAL_MS);
    }
}
