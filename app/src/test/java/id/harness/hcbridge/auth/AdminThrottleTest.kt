package id.harness.hcbridge.auth

import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test

class AdminThrottleTest {
    @Before fun prepare() = AdminThrottle.resetForTest()
    @After fun clean() = AdminThrottle.resetForTest()

    @Test fun testResetRemovesLockoutFromPreviousCase() {
        repeat(AdminGate.MAX_FAILURES) { AdminThrottle.failure(1_000L) }
        assertTrue(AdminThrottle.lockedFor(1_001L) > 0)
        AdminThrottle.resetForTest()
        assertEquals(0L, AdminThrottle.lockedFor(1_001L))
        assertFalse(AdminThrottle.failure(1_002L))
    }

    @Test fun successfulAuthenticationDoesNotShortenAnActiveLockout() {
        repeat(AdminGate.MAX_FAILURES) { AdminThrottle.failure(1_000L) }
        val locked = AdminThrottle.lockedFor(1_001L)
        assertTrue(locked > 0)
        AdminThrottle.success()
        assertEquals(locked, AdminThrottle.lockedFor(1_001L))
    }
}
