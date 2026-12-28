package com.overdrive.app.setup;

import java.util.Locale;

/**
 * Names the car from BYD's numeric car-type code when the build model is generic ("BYD AUTO",
 * or "DiLink5.0 For BYD AUTO" on DiLink 5) and so names nothing. Display and fallback evidence only: the model the owner
 * picked always wins, and nothing here writes a setting.
 *
 * <p>The code space is not documented by BYD, so every row is one code seen on one car,
 * pinned to the platform it was seen on and cited. Codes seen elsewhere that are not in the
 * table: {@code persist.sys.vehicle_40d_code=138} on a D50F (DiLink 5, its model is not
 * generic either), which does not collide.
 */
public final class BydCarTypeCodes {

    /** {@code persist.sys.car.type}. */
    public static final String CAR_TYPE_PROPERTY = "persist.sys.car.type";
    /** {@code persist.sys.vehicle_40d_code}; matched {@link #CAR_TYPE_PROPERTY} on the cars seen. */
    public static final String CODE_40D_PROPERTY = "persist.sys.vehicle_40d_code";

    /** One car-type code on one platform. */
    public static final class Entry {
        public final int code;
        /** Core version of the build identity ("DiLink3.0" = 3) the code was seen on. */
        public final int coreVersion;
        /** Manifest model id. */
        public final String modelId;
        /** Nominal pack size (kWh) of every trim this code covers. */
        public final double nominalKwh;

        Entry(int code, int coreVersion, String modelId, double nominalKwh) {
            this.code = code;
            this.coreVersion = coreVersion;
            this.modelId = modelId;
            this.nominalKwh = nominalKwh;
        }
    }

    private static final Entry[] TABLE = {
        // #2095: BYD Seal 6 EV / Qin L EV, right-hand drive (Malaysia), Braveheart v70.1, HU
        // 13.1.33.2510254.1: ro.product.model=BYD AUTO, ro.build.product=DiLink3.0,
        // persist.sys.car.type=191, persist.sys.vehicle_40d_code=191,
        // persist.sys.model_variant.model=qin. Both Malaysian trims carry the 56.64 kWh Blade.
        new Entry(191, 3, "seal6-ev", 56.64),
        // #2336: 2025 BYD Song Plus EV, 520 km CLTC / 71.8 kWh, Braveheart v71.1, HU
        // 23.1.83.2602236.1: ro.product.model=DiLink5.0 For BYD AUTO, ro.build.product=DiLink5.0,
        // persist.sys.car.type=243, persist.sys.vehicle_40d_code=0. Seen on the 71.8 kWh trim only;
        // the 605 km trim (87.04 kWh) is unconfirmed, and the owner can set the capacity.
        new Entry(243, 5, "song-plus-ev", 71.8),
    };

    private BydCarTypeCodes() {}

    /**
     * The table row for this head unit, or null.
     *
     * @param buildModel {@code ro.product.model}; only the generic "BYD AUTO" is looked up,
     *     a model that names the car speaks for itself
     * @param buildProduct {@code ro.build.product}, for the core version
     * @param carType {@code persist.sys.car.type}
     * @param code40d {@code persist.sys.vehicle_40d_code}; when both are set they must agree
     */
    public static Entry lookup(String buildModel, String buildProduct, String carType, String code40d) {
        if (!isGenericModel(buildModel)) return null;
        int type = parseCode(carType);
        int other = parseCode(code40d);
        if (type > 0 && other > 0 && type != other) return null;
        int code = type > 0 ? type : other;
        if (code <= 0) return null;
        int core = coreVersion(buildProduct);
        for (Entry e : TABLE) {
            if (e.code == code && e.coreVersion == core) return e;
        }
        return null;
    }

    /** The manifest model id for this head unit, or null. */
    public static String modelId(String buildModel, String buildProduct, String carType, String code40d) {
        Entry e = lookup(buildModel, buildProduct, carType, code40d);
        return e != null ? e.modelId : null;
    }

    static boolean isGenericModel(String buildModel) {
        if (buildModel == null) return false;
        String m = buildModel.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        // "DiLink5.0 For BYD AUTO" (#2336) names only the head unit; "D50F_LC for BYD AUTO" names the car.
        return m.equals("byd auto") || m.matches("dilink[0-9]\\.[0-9] for byd auto");
    }

    /** The numeric code in {@code raw}, or -1. */
    public static int parseCode(String raw) {
        if (raw == null) return -1;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 6) return -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
        }
        return Integer.parseInt(s);
    }

    /** "DiLink3.0" → 3; -1 when the product names no single-digit DiLink version. */
    static int coreVersion(String buildProduct) {
        if (buildProduct == null) return -1;
        String p = buildProduct.trim().toLowerCase(Locale.ROOT);
        if (!p.startsWith("dilink") || p.length() < 7) return -1;
        char c = p.charAt(6);
        if (c < '0' || c > '9') return -1;
        if (p.length() > 7 && p.charAt(7) >= '0' && p.charAt(7) <= '9') return -1;
        return c - '0';
    }
}
