package dev.cyclelab.app

import dev.cyclelab.core.fitness.AthleteSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A hand-set FTP applies from the day it's saved, so it never rescores older rides (blind review, 2026-12-05). */
class FtpOverrideStampTest {
    private val today = 20_000L

    @Test fun settingOrChangingFtpStampsToday() {
        val set = stampFtpOverride(AthleteSettings(), AthleteSettings(ftpOverride = 250.0), today)
        assertEquals(today, set.ftpOverrideFromDay)
        val old = AthleteSettings(ftpOverride = 250.0, ftpOverrideFromDay = today - 30)
        assertEquals(today, stampFtpOverride(old, old.copy(ftpOverride = 260.0), today).ftpOverrideFromDay)
    }

    @Test fun otherEditsKeepTheDayAndClearingClearsIt() {
        val old = AthleteSettings(ftpOverride = 250.0, ftpOverrideFromDay = today - 30)
        assertEquals(today - 30, stampFtpOverride(old, old.copy(weightKg = 70.0), today).ftpOverrideFromDay)
        assertNull(stampFtpOverride(old, old.copy(ftpOverride = null), today).ftpOverrideFromDay)
    }
}
