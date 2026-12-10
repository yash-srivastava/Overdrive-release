package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.junit.Test;

/**
 * Event values read through the per-class field table give what a getField per read gave: the public
 * field where the class has one, the boxed value's own number or string otherwise.
 */
public class BydDeviceHelperValueFieldsTest {

    /** Shaped like BYDAutoEventValue: public value fields. */
    public static class EventValue {
        public int intValue;
        public double doubleValue;
        public float floatValue;
        public String stringValue;
    }

    /** A float-carrying event without the double field. */
    public static class FloatOnly {
        public float floatValue;
    }

    /** Value fields of the wrong types: the typed reads fail and fall back as before. */
    public static class WrongTypes {
        public String intValue = "7";
        public Object doubleValue = "x";
        public int stringValue = 3;
    }

    public static class Base {
        public int intValue = 41;
    }

    public static class Inherited extends Base { }

    @Test public void valuesReadAsGetFieldReadThem() {
        EventValue v = new EventValue();
        v.intValue = -3;
        v.doubleValue = 12.5;
        v.floatValue = 1.25f;
        v.stringValue = "on";
        for (int round = 0; round < 3; round++) {
            assertEquals(-3, BydDeviceHelper.getIntValue(v));
            assertEquals(12.5, BydDeviceHelper.getDoubleValue(v), 0.0);
            assertEquals("on", BydDeviceHelper.getStringValue(v));
        }
        FloatOnly f = new FloatOnly();
        f.floatValue = 2.75f;
        assertEquals(2.75, BydDeviceHelper.getDoubleValue(f), 0.0);
        assertEquals(Integer.MIN_VALUE, BydDeviceHelper.getIntValue(f));
        assertNull(BydDeviceHelper.getStringValue(f));

        assertEquals(7, BydDeviceHelper.getIntValue(7));
        assertEquals(9, BydDeviceHelper.getIntValue(9L));
        assertEquals(9.5, BydDeviceHelper.getDoubleValue(9.5), 0.0);
        assertEquals(4.0, BydDeviceHelper.getDoubleValue(4), 0.0);
        assertEquals("text", BydDeviceHelper.getStringValue("text"));
        assertEquals(Integer.MIN_VALUE, BydDeviceHelper.getIntValue("text"));
        assertEquals(Double.NaN, BydDeviceHelper.getDoubleValue("text"), 0.0);
        assertNull(BydDeviceHelper.getStringValue(5));

        WrongTypes w = new WrongTypes();
        assertEquals(Integer.MIN_VALUE, BydDeviceHelper.getIntValue(w));
        assertEquals(Double.NaN, BydDeviceHelper.getDoubleValue(w), 0.0);
        assertNull(BydDeviceHelper.getStringValue(w));

        assertEquals(41, BydDeviceHelper.getIntValue(new Inherited()));
        assertEquals(Integer.MIN_VALUE, BydDeviceHelper.getIntValue(null));
        assertEquals(Double.NaN, BydDeviceHelper.getDoubleValue(null), 0.0);
        assertNull(BydDeviceHelper.getStringValue(null));
    }

    @Test public void aClassFieldTableIsBuiltOnce() throws Exception {
        assertEquals(EventValue.class.getField("intValue"), BydDeviceHelper.valueField(EventValue.class, 0));
        assertEquals(Base.class.getField("intValue"), BydDeviceHelper.valueField(Inherited.class, 0));
        assertSame(BydDeviceHelper.valueField(EventValue.class, 1), BydDeviceHelper.valueField(EventValue.class, 1));
        assertNull(BydDeviceHelper.valueField(Integer.class, 0));
        assertNull(BydDeviceHelper.valueField(FloatOnly.class, 1));
    }
}
