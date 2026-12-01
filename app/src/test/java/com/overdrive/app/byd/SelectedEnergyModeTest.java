package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.logging.DaemonLogger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;

/** Pins the EV/HEV value maps and the order in which the car's witnesses decide. */
public class SelectedEnergyModeTest {
    private static final int U = BydVehicleData.UNAVAILABLE;
    private static final int EV = BydDataCollector.ENERGY_MODE_EV;
    private static final int FORCE_EV = BydDataCollector.ENERGY_MODE_FORCE_EV;
    private static final int HEV = BydDataCollector.ENERGY_MODE_HEV;

    private DaemonLogger.Config originalLoggerConfig;

    @Before
    public void quietLogs() {
        originalLoggerConfig = DaemonLogger.getConfig();
        DaemonLogger.configure(DaemonLogger.Config.defaults().withConsoleLog(false).withFileLog(false));
    }

    @After
    public void restoreLogs() {
        DaemonLogger.configure(originalLoggerConfig);
    }

    @Test
    public void registerUsesTheEncodingSetEnergyModeWrites() {
        assertEquals(EV, SelectedEnergyMode.fromRegister(1));
        assertEquals(HEV, SelectedEnergyMode.fromRegister(2));
        assertEquals(FORCE_EV, SelectedEnergyMode.fromRegister(3));
        // The raw values the write path sends decode back to the mode that was asked for.
        assertEquals(EV, SelectedEnergyMode.fromRegister(VehicleActuatorBridge.rawEnergyModeValue(EV)));
        assertEquals(HEV, SelectedEnergyMode.fromRegister(VehicleActuatorBridge.rawEnergyModeValue(HEV)));
    }

    @Test
    public void registerValuesOutsideTheSelectorDecideNothing() {
        for (int raw : new int[] {0, 4, 5, 255, 65535, -10011, -2147482645, U}) {
            assertEquals("raw " + raw, U, SelectedEnergyMode.fromRegister(raw));
        }
    }

    @Test
    public void lampReadsOneAsLitAndZeroOrTwoAsOff() {
        assertEquals(1, SelectedEnergyMode.lamp(1));
        assertEquals(0, SelectedEnergyMode.lamp(0));
        assertEquals(0, SelectedEnergyMode.lamp(2));
        for (int raw : new int[] {3, 33, 8353, 65535, -10011, U}) {
            assertEquals("raw " + raw, U, SelectedEnergyMode.lamp(raw));
        }
    }

    @Test
    public void aLampPairDecidesOnlyWithOneLitAndTheOtherOff() {
        assertEquals(EV, SelectedEnergyMode.fromLamps(1, 0));
        assertEquals(EV, SelectedEnergyMode.fromLamps(1, 2));
        assertEquals(HEV, SelectedEnergyMode.fromLamps(0, 1));
        assertEquals(HEV, SelectedEnergyMode.fromLamps(2, 1));
        assertEquals(U, SelectedEnergyMode.fromLamps(1, 1));
        assertEquals(U, SelectedEnergyMode.fromLamps(0, 0));
        assertEquals(U, SelectedEnergyMode.fromLamps(2, 2));
        assertEquals(U, SelectedEnergyMode.fromLamps(1, U));
        assertEquals(U, SelectedEnergyMode.fromLamps(U, 1));
        assertEquals(U, SelectedEnergyMode.fromLamps(8353, 65535));
    }

    @Test
    public void lampsDecideBeforeTheLampTableAndTheRegister() {
        SelectedEnergyMode lamps = SelectedEnergyMode.resolve(true, 0, 1, 1, 0, 1, U);
        assertTrue(lamps.isHev());
        assertEquals(SelectedEnergyMode.FROM_LAMPS, lamps.source);
        assertTrue(lamps.registerDisagrees());

        SelectedEnergyMode table = SelectedEnergyMode.resolve(true, 1, 1, 1, 0, 2, U);
        assertTrue(table.isEv());
        assertEquals(SelectedEnergyMode.FROM_LAMP_TABLE, table.source);
        assertTrue(table.registerDisagrees());

        SelectedEnergyMode register = SelectedEnergyMode.resolve(true, U, U, U, U, 2, U);
        assertTrue(register.isHev());
        assertEquals(SelectedEnergyMode.FROM_REGISTER, register.source);
        assertFalse(register.registerDisagrees());
    }

    @Test
    public void forcedEvShowsAsEvAndAgreesWithTheEvLamp() {
        SelectedEnergyMode forced = SelectedEnergyMode.resolve(true, U, U, U, U, 3, U);
        assertEquals(FORCE_EV, forced.mode);
        assertTrue(forced.isEv());
        assertFalse(forced.isHev());
        assertTrue(forced.witnesses().startsWith("shown=force_ev source=register"));
        assertFalse(SelectedEnergyMode.resolve(true, 1, 0, U, U, 3, U).registerDisagrees());
    }

    @Test
    public void aHybridThatReportsNothingShowsNoMode() {
        // DM-i trims leave the register at 0; the old SDK-constant fallback guessed from it.
        SelectedEnergyMode silent = SelectedEnergyMode.resolve(true, U, U, U, U, 0, 23);
        assertEquals(U, silent.mode);
        assertFalse(silent.isEv());
        assertFalse(silent.isHev());
        assertEquals(SelectedEnergyMode.FROM_NONE, silent.source);
    }

    @Test
    public void carsWithoutAnEngineNeverShowAMode() {
        // Battery-electric cars read register 3, which is forced EV on a hybrid.
        assertSame(SelectedEnergyMode.NONE, SelectedEnergyMode.resolve(false, 1, 0, 1, 0, 3, 1));
        assertFalse(SelectedEnergyMode.NONE.isEv());
        assertFalse(SelectedEnergyMode.NONE.isHev());
    }

    @Test
    public void drivetrainStateFollowsTheEnergyFlowPage() {
        assertEquals("idle", SelectedEnergyMode.drivetrainOf(0));
        for (int state = 1; state <= 6; state++) assertEquals("electric", SelectedEnergyMode.drivetrainOf(state));
        for (int state = 7; state <= 33; state++) assertEquals("engine", SelectedEnergyMode.drivetrainOf(state));
        assertEquals(null, SelectedEnergyMode.drivetrainOf(255));
        assertEquals(null, SelectedEnergyMode.drivetrainOf(-1));
        assertEquals(null, SelectedEnergyMode.drivetrainOf(U));
    }

    @Test
    public void theLogLineKeepsTheLiveStateOutOfTheChangeKey() {
        SelectedEnergyMode engine = SelectedEnergyMode.resolve(true, U, U, 0, 1, 2, 17);
        SelectedEnergyMode electric = SelectedEnergyMode.resolve(true, U, U, 0, 1, 2, 3);
        assertEquals("shown=hev source=lamp-table lamps=-/- table=0/1 register=2", engine.witnesses());
        assertEquals(engine.witnesses(), electric.witnesses());
        assertEquals(engine.witnesses() + " state=17(engine)", engine.describe());
        assertEquals(electric.witnesses() + " state=3(electric)", electric.describe());
    }

    @Test
    public void legacyCollectorReadsTheLampsFirstAndFallsBackToTheTableAndRegister() throws Exception {
        FakeInstrument instrument = new FakeInstrument();
        FakeEnergy energy = new FakeEnergy();
        BydDataCollector collector = collectorWith(instrument, energy);

        instrument.evLamp = 0;
        instrument.hevLamp = 1;
        energy.mode = 1;
        SelectedEnergyMode lamps = collector.readSelectedEnergyNow(true);
        assertTrue(lamps.isHev());
        assertEquals(SelectedEnergyMode.FROM_LAMPS, lamps.source);
        assertEquals(0, instrument.tableReads);

        instrument.evLamp = 65535;
        instrument.hevLamp = 65535;
        instrument.evTable = 1;
        instrument.hevTable = 0;
        SelectedEnergyMode table = collector.readSelectedEnergyNow(true);
        assertTrue(table.isEv());
        assertEquals(SelectedEnergyMode.FROM_LAMP_TABLE, table.source);
        assertEquals(2, instrument.tableReads);

        instrument.evTable = -10011;
        instrument.hevTable = -10011;
        energy.mode = 2;
        energy.state = 17;
        SelectedEnergyMode register = collector.readSelectedEnergyNow(true);
        assertTrue(register.isHev());
        assertEquals(SelectedEnergyMode.FROM_REGISTER, register.source);
        assertEquals(17, register.energyState);
    }

    @Test
    public void collectorReadsNothingForACarWithoutAnEngine() throws Exception {
        FakeInstrument instrument = new FakeInstrument();
        FakeEnergy energy = new FakeEnergy();
        BydDataCollector collector = collectorWith(instrument, energy);

        assertSame(SelectedEnergyMode.NONE, collector.readSelectedEnergyNow(false));
        assertEquals(0, instrument.reads + instrument.tableReads + energy.reads);
    }

    private static BydDataCollector collectorWith(Object instrument, Object energy) throws Exception {
        Constructor<BydDataCollector> constructor = BydDataCollector.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        BydDataCollector collector = constructor.newInstance();
        set(collector, "instrumentDevice", instrument);
        set(collector, "energyDevice", energy);
        return collector;
    }

    private static void set(BydDataCollector collector, String name, Object value) throws Exception {
        Field field = BydDataCollector.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(collector, value);
    }

    /** The legacy instrument device: 2-in-1 lamp getters and the malfunction lamp table. */
    public static final class FakeInstrument {
        public static final int MALFUNCTION_EV = 20;
        public static final int MALFUNCTION_HEV = 21;
        int evLamp = 65535;
        int hevLamp = 65535;
        int evTable = -10011;
        int hevTable = -10011;
        int reads;
        int tableReads;

        public int getEVIndicatorState() {
            reads++;
            return evLamp;
        }

        public int getHEVIndicatorState() {
            reads++;
            return hevLamp;
        }

        public int getMalfunctionInfo(int type) {
            tableReads++;
            return type == MALFUNCTION_EV ? evTable : type == MALFUNCTION_HEV ? hevTable : -2147482645;
        }
    }

    /** The legacy energy device: getEnergyMode returns the raw instrument register. */
    public static final class FakeEnergy {
        int mode;
        int state = 255;
        int reads;

        public int getEnergyMode() {
            reads++;
            return mode;
        }

        public int getEnergyState() {
            reads++;
            return state;
        }
    }
}
