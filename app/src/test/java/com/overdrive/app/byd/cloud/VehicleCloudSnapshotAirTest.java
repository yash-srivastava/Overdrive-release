package com.overdrive.app.byd.cloud;

import static org.junit.Assert.assertEquals;

import org.json.JSONObject;
import org.junit.Test;

/** The cloud's air fields: the cabin's PM2.5 is a reading, its outside "state" is not. */
public class VehicleCloudSnapshotAirTest {

    @Test
    public void takesTheCabinValueFromVehicleInfoThenHvac() throws Exception {
        JSONObject vehicleInfo = new JSONObject().put("pm", 25).put("pm25StateOutCar", 2);
        assertEquals(25, VehicleCloudSnapshot.fromVehicleInfo(vehicleInfo, null).build().pm25Inside);

        JSONObject hvac = new JSONObject().put("pm", 31).put("pm25StateOutCar", 1);
        assertEquals(31, VehicleCloudSnapshot.fromVehicleInfo(new JSONObject(), hvac).build().pm25Inside);
    }

    @Test
    public void anAbsentCabinValueStaysTheSentinel() throws Exception {
        JSONObject vehicleInfo = new JSONObject().put("pm25StateOutCar", 3);
        assertEquals(-1, VehicleCloudSnapshot.fromVehicleInfo(vehicleInfo, null).build().pm25Inside);
    }

    @Test
    public void theOutsideStateIsNotKeptAsAReading() {
        for (java.lang.reflect.Field f : VehicleCloudSnapshot.class.getFields()) {
            if (f.getName().toLowerCase(java.util.Locale.ROOT).contains("pm25")) {
                assertEquals("pm25Inside", f.getName());
            }
        }
    }
}
