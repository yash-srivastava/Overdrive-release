package com.overdrive.app.byd.cloud;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BydCloudDeterrentSafetyTest {

    @Test
    public void impactCooldownHasASixtySecondFloor() {
        assertEquals(60_000L, BydCloudDeterrent.impactCooldownMs(15));
        assertEquals(60_000L, BydCloudDeterrent.impactCooldownMs(60));
        assertEquals(120_000L, BydCloudDeterrent.impactCooldownMs(120));
    }

    @Test
    public void hornBudgetAllowsThreeCommandsPerRollingTenMinutes() {
        BydCloudDeterrent.RollingHornBudget budget =
                new BydCloudDeterrent.RollingHornBudget();
        budget.record(1_000L);
        budget.record(2_000L);
        budget.record(3_000L);

        assertTrue(budget.isExhausted(4_000L));
        assertFalse(budget.isExhausted(601_000L));
    }

    @Test
    public void impactReportsAreIgnoredWhileCommandRunsAndAfterItReturns() {
        assertTrue(BydCloudDeterrent.shouldIgnoreImpactReport(true, 0L, 1_000L));
        assertTrue(BydCloudDeterrent.shouldIgnoreImpactReport(false, 5_000L, 14_999L));
        assertFalse(BydCloudDeterrent.shouldIgnoreImpactReport(false, 5_000L, 15_000L));
    }
}
