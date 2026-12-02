package com.overdrive.app.trips;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class TripPricingTest {
    private final TripConfig config = new TripConfig();
    private final TripRecord trip = new TripRecord();

    public TripPricingTest() {
        config.setElectricityRate(0.30);
        config.setCurrency("€");
        config.setFuelPricePerL(1.75);
        config.setTankCapacityL(40);
    }

    @Test
    public void electricTripUsesChargeCurrencyAndRetainsCents() throws Exception {
        JSONObject charge = new JSONObject().put("rate", .11).put("currency", "CHF ").put("tariffLabel", "Garage");
        TripPricing.apply(trip, 2, config, charge);
        assertEquals("CHF ", trip.currency);
        assertEquals("charge", trip.rateSource);
        assertEquals("Garage", trip.rateLabel);
        assertEquals(.22, trip.tripCost, .000001);
    }

    @Test
    public void invalidConfiguredRatesDoNotPoisonTripPricingOrConfigJson() throws Exception {
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY, -1, 0, 100000, Double.MAX_VALUE}) {
            config.setElectricityRate(0.30);
            config.setElectricityRate(invalid);
            assertEquals(0, config.getElectricityRate(), 0);
            JSONObject json = config.toJson();
            assertEquals(0, json.getDouble("electricityRate"), 0);
            assertEquals("€", json.getString("currency"));

            TripPricing.apply(trip, 2, config, null);
            assertEquals("config", trip.rateSource);
            assertEquals(0, trip.electricityRate, 0);
            assertEquals(0, trip.electricCost, 0);
            assertEquals(0, trip.tripCost, 0);
        }
    }

    @Test
    public void validConfiguredRatesAndRecordedTariffsRemainUsable() throws Exception {
        for (double valid : new double[]{0.001, 0.30, 99999.99}) {
            config.setElectricityRate(valid);
            assertEquals(valid, config.getElectricityRate(), 0);
            TripPricing.apply(trip, 2, config, null);
            assertEquals(2 * valid, trip.tripCost, 0.000001);
        }
        config.setElectricityRate(Double.POSITIVE_INFINITY);
        JSONObject charge = new JSONObject().put("rate", 0.11).put("currency", "€");
        TripPricing.apply(trip, 2, config, charge);
        assertEquals("charge", trip.rateSource);
        assertEquals(0.22, trip.tripCost, 0.000001);
    }

    @Test
    public void invalidRecordedTariffsFallBackToConfiguredRateAndCurrency() throws Exception {
        JSONObject charge = new JSONObject().put("currency", "CHF ").put("tariffLabel", "Garage");
        for (Object invalid : new Object[]{-1, 0, 100000, Double.MAX_VALUE,
                "NaN", "Infinity", "-Infinity", "invalid"}) {
            // First select a valid tariff so the fallback must also clear its provenance.
            charge.put("rate", 0.11);
            TripPricing.apply(trip, 2, config, charge);
            assertEquals("charge", trip.rateSource);
            assertEquals("Garage", trip.rateLabel);

            charge.put("rate", invalid);
            TripPricing.apply(trip, 2, config, charge);
            assertEquals("config", trip.rateSource);
            assertEquals("", trip.rateLabel);
            assertEquals(config.getCurrency(), trip.currency);
            assertEquals(0.30, trip.electricityRate, 0);
            assertEquals(0.60, trip.electricCost, 0.000001);
            assertEquals(0.60, trip.tripCost, 0.000001);
        }
    }

    @Test
    public void recordedTariffsBelowUpperLimitRemainUsable() throws Exception {
        JSONObject charge = new JSONObject().put("rate", 99999.99)
                .put("currency", "CHF ").put("tariffLabel", "Garage");
        TripPricing.apply(trip, 2, config, charge);
        assertEquals("charge", trip.rateSource);
        assertEquals("Garage", trip.rateLabel);
        assertEquals("CHF ", trip.currency);
        assertEquals(99999.99, trip.electricityRate, 0);
        assertEquals(199999.98, trip.tripCost, 0.000001);
    }

    @Test
    public void meteredHybridFuelKeepsBothLegsInOneCurrency() throws Exception {
        trip.isPhev = true;
        trip.fuelConStart = 100;
        trip.fuelConEnd = 101;
        trip.fuelPctStart = 80;
        trip.fuelPctEnd = 70;
        JSONObject charge = new JSONObject().put("rate", .11).put("currency", "CHF ");
        TripPricing.apply(trip, 2, config, charge);
        assertEquals("€", trip.currency);
        assertEquals("config", trip.rateSource);
        assertEquals(2.35, trip.tripCost, .000001);
        // Same-currency tariff applies to the electric leg alongside metered petrol.
        charge.put("currency", "€");
        TripPricing.apply(trip, 2, config, charge);
        assertEquals(1.97, trip.tripCost, .000001);
    }

    @Test
    public void petrolUsesGaugeAfterCounterResetAndHonoursMeasuredZero() {
        trip.isPhev = true;
        trip.fuelConStart = 20;
        trip.fuelConEnd = 10;
        trip.fuelPctStart = 80;
        trip.fuelPctEnd = 77;
        TripPricing.apply(trip, 0, config, null);
        assertEquals(2.10, trip.tripCost, .000001);
        trip.fuelConEnd = 20;
        TripPricing.apply(trip, 0, config, null);
        assertEquals(0, trip.tripCost, 0);
    }

    @Test
    public void nonFiniteCountersFallBackToValidGauge() {
        trip.fuelPctStart = 80;
        trip.fuelPctEnd = 75;
        trip.fuelConStart = 10;
        for (double invalid : new double[]{Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN}) {
            trip.fuelConEnd = invalid;
            assertEquals(2.0, TripPricing.litresUsed(trip, 40), .000001);
            trip.fuelConStart = invalid;
            trip.fuelConEnd = 12;
            assertEquals(2.0, TripPricing.litresUsed(trip, 40), .000001);
            trip.fuelConStart = 10;
        }
        trip.fuelConStart = Double.POSITIVE_INFINITY;
        trip.fuelConEnd = Double.POSITIVE_INFINITY;
        assertEquals(2.0, TripPricing.litresUsed(trip, 40), .000001);
    }

    @Test
    public void invalidGaugePercentagesDoNotProduceFuelUsage() {
        for (double invalid : new double[]{101, 255, -1, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY, Double.NaN}) {
            trip.fuelPctStart = invalid;
            trip.fuelPctEnd = 50;
            assertEquals(0, TripPricing.litresUsed(trip, 40), 0);
            trip.fuelPctStart = 100;
            trip.fuelPctEnd = invalid;
            assertEquals(0, TripPricing.litresUsed(trip, 40), 0);
        }
    }

    @Test
    public void gaugeFallbackRequiresFinitePositiveTankCapacity() {
        trip.fuelPctStart = 100;
        trip.fuelPctEnd = 0;
        for (double invalid : new double[]{0, -1, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY, Double.NaN}) {
            assertEquals(0, TripPricing.litresUsed(trip, invalid), 0);
        }
        assertEquals(40, TripPricing.litresUsed(trip, 40), 0);
    }

    @Test
    public void validCounterRemainsAuthoritativeEvenWithInvalidGauge() {
        trip.fuelConStart = 10;
        trip.fuelConEnd = 12;
        trip.fuelPctStart = 255;
        trip.fuelPctEnd = -1;
        assertEquals(2, TripPricing.litresUsed(trip, Double.NaN), 0);
        trip.fuelConEnd = 10;
        assertEquals(0, TripPricing.litresUsed(trip, 40), 0);
    }

    @Test
    public void invalidFuelCounterDoesNotPoisonTripCost() {
        trip.isPhev = true;
        trip.fuelConStart = 10;
        trip.fuelConEnd = Double.POSITIVE_INFINITY;
        trip.fuelPctStart = 80;
        trip.fuelPctEnd = 75;
        TripPricing.apply(trip, 2, config, null);
        assertEquals(2, trip.litresUsed, .000001);
        assertEquals(3.50, trip.fuelCost, .000001);
        assertEquals(4.10, trip.tripCost, .000001);
    }

}
