package com.overdrive.app.byd;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TyreTemperatureFailureTest {
    @Test
    public void provenGetterSurvivesSdkFailureDuringRestart() {
        assertTrue(BydDataCollector.isTransientTyreTemperatureFailure(-2147482648.0, true));
        assertTrue(BydDataCollector.isTransientTyreTemperatureFailure(
                BydFeatureIds.INVALID_VALUE, true));
        assertTrue(BydDataCollector.isTransientTyreTemperatureFailure(Integer.MIN_VALUE, true));
    }

    @Test
    public void unprovenGetterAndOrdinaryOutOfRangeValuesStillAllowFallback() {
        assertFalse(BydDataCollector.isTransientTyreTemperatureFailure(-2147482648.0, false));
        assertFalse(BydDataCollector.isTransientTyreTemperatureFailure(3000.0, true));
        assertFalse(BydDataCollector.isTransientTyreTemperatureFailure(22.0, true));
    }
}
