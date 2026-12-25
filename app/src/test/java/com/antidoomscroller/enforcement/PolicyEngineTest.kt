package com.antidoomscroller.enforcement

import com.antidoomscroller.model.CachedGrant
import com.antidoomscroller.model.GRANT_REST_OF_DAY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyEngineTest {
    private val minute = PolicyEngine.MINUTE_MS

    private fun grant(
        id: String,
        minutes: Int = 15,
        pkg: String = "com.instagram.android",
        day: String = "2026-12-24",
        epoch: Int = 0,
    ) = CachedGrant(
        id = id,
        requestId = "r-$id",
        packageName = pkg,
        appLabel = "Instagram",
        grantMinutes = minutes,
        dayKey = day,
        source = "code",
        capEpoch = epoch,
    )

    @Test
    fun baseLimitLocksExactlyAtCap() {
        assertFalse(
            PolicyEngine.isLocked(
                "com.instagram.android", 60, 60 * minute - 1,
                emptyList(), "2026-12-24",
            ),
        )
        assertTrue(
            PolicyEngine.isLocked(
                "com.instagram.android", 60, 60 * minute,
                emptyList(), "2026-12-24",
            ),
        )
    }

    @Test
    fun inactiveLimitNeverLocks() {
        assertFalse(
            PolicyEngine.isLocked(
                "com.instagram.android", 0, 999 * minute,
                listOf(grant("g", GRANT_REST_OF_DAY)), "2026-12-24",
            ),
        )
    }

    @Test
    fun topUpExtendsTheLimitAndNeedsNetworkToRedeemInLiveMode() {
        val grants = listOf(grant("g1", 15))
        assertEquals(75 * minute, PolicyEngine.effectiveLimitMs(60, "com.instagram.android", grants, "2026-12-24"))
        assertFalse(PolicyEngine.isLocked("com.instagram.android", 60, 70 * minute, grants, "2026-12-24"))
        assertTrue(PolicyEngine.isLocked("com.instagram.android", 60, 75 * minute, grants, "2026-12-24"))
    }

    @Test
    fun topUpsStackOnlyForToday() {
        val grants = listOf(
            grant("g1", 15),
            grant("g2", 30),
            grant("g3", 60, day = "2026-12-23"),
            grant("g4", 60, pkg = "com.other.app"),
        )
        assertEquals(105 * minute, PolicyEngine.effectiveLimitMs(60, "com.instagram.android", grants, "2026-12-24"))
        assertEquals(60 * minute, PolicyEngine.effectiveLimitMs(60, "com.instagram.android", grants, "2026-12-25"))
    }

    @Test
    fun changingTheCapInvalidatesOlderTopUps() {
        // +15 was issued while the cap epoch was 1; the partner later saved a new cap (epoch 3).
        val grants = listOf(
            grant("old", 15, epoch = 1),
            grant("old-rest", GRANT_REST_OF_DAY, epoch = 2),
            grant("current", 30, epoch = 3),
        )
        // New cap: 10 min base + 30 min from the current epoch only = 40 min.
        assertEquals(40 * minute, PolicyEngine.effectiveLimitMs(10, "com.instagram.android", grants, "2026-12-24", 3))
        assertFalse(PolicyEngine.hasRestOfDay("com.instagram.android", grants, "2026-12-24", 3))
        assertFalse(PolicyEngine.isLocked("com.instagram.android", 10, 35 * minute, grants, "2026-12-24", 3))
        assertTrue(PolicyEngine.isLocked("com.instagram.android", 10, 40 * minute, grants, "2026-12-24", 3))

        // Right after the cap is removed/re-added (epoch 4) no top-ups count until a new one is issued.
        assertEquals(10 * minute, PolicyEngine.effectiveLimitMs(10, "com.instagram.android", grants, "2026-12-24", 4))
        assertTrue(PolicyEngine.isLocked("com.instagram.android", 10, 10 * minute, grants, "2026-12-24", 4))

        // A rest-of-day grant only unlocks its own epoch, never a newer cap.
        assertEquals(25 * minute, PolicyEngine.effectiveLimitMs(10, "com.instagram.android", grants, "2026-12-24", 1))
        assertFalse(PolicyEngine.isLocked("com.instagram.android", 10, 999 * minute, grants, "2026-12-24", 2))
        assertTrue(PolicyEngine.isLocked("com.instagram.android", 10, 25 * minute, grants, "2026-12-24", 1))
    }

    @Test
    fun restOfDayUnlocksOnlyThatAppAndDay() {
        val grants = listOf(
            grant("all-day", GRANT_REST_OF_DAY),
            grant("other-app", GRANT_REST_OF_DAY, pkg = "com.other.app"),
        )
        assertNull(PolicyEngine.effectiveLimitMs(60, "com.instagram.android", grants, "2026-12-24"))
        assertFalse(PolicyEngine.isLocked("com.instagram.android", 60, 500 * minute, grants, "2026-12-24"))
        assertTrue(PolicyEngine.hasRestOfDay("com.instagram.android", grants, "2026-12-24"))
        assertFalse(PolicyEngine.hasRestOfDay("com.instagram.android", grants, "2026-12-25"))
        // A rest-of-day grant for another app must not leak across apps.
        assertFalse(PolicyEngine.isLocked("com.other.app", 60, 10 * minute, grants, "2026-12-24"))
        assertTrue(PolicyEngine.isLocked("com.third.app", 60, 61 * minute, grants, "2026-12-24"))
    }

    @Test
    fun restOfDayWinsOverAnyAmountOfUsageAndOtherTopUps() {
        val grants = listOf(grant("g1", 15), grant("g2", GRANT_REST_OF_DAY), grant("g3", 15))
        assertNull(PolicyEngine.effectiveLimitMs(60, "com.instagram.android", grants, "2026-12-24"))
        assertFalse(PolicyEngine.isLocked("com.instagram.android", 60, Long.MAX_VALUE / 2, grants, "2026-12-24"))
    }

    @Test
    fun dayKeyUsesHouseholdTimezone() {
        // 2026-12-24 20:00 UTC is 2026-12-25 01:30 in India (UTC+5:30).
        val instant = 1_798_142_400_000L
        assertEquals("2026-12-24", PolicyEngine.dayKey(instant, "UTC"))
        assertEquals("2026-12-25", PolicyEngine.dayKey(instant, "Asia/Kolkata"))
        assertEquals("2026-12-24", PolicyEngine.dayKey(instant, "America/New_York"))
    }

    @Test
    fun unknownTimezoneFallsBackInsteadOfCrashing() {
        val instant = 1_798_142_400_000L
        assertEquals(
            PolicyEngine.dayKey(instant, java.time.ZoneId.systemDefault().id),
            PolicyEngine.dayKey(instant, "Not/AZone"),
        )
    }

    @Test
    fun formatsDurationsForTheUi() {
        assertEquals("0m", PolicyEngine.formatDuration(-5_000L))
        assertEquals("59m", PolicyEngine.formatDuration(59 * minute + 59_000L))
        assertEquals("1h", PolicyEngine.formatDuration(60 * minute))
        assertEquals("1h 15m", PolicyEngine.formatDuration(75 * minute))
        assertEquals("4:32", PolicyEngine.formatClock(272_900L))
        assertEquals("0:00", PolicyEngine.formatClock(-1_000L))
    }
}
