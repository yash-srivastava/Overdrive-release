package com.overdrive.app.voice;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.overdrive.app.briefing.app.TripBriefingLauncher;

import java.net.URLDecoder;

/**
 * The shell daemon opens OverDrive's own map for voice navigation. It runs in the app
 * process and is exported behind android.permission.DUMP, which the shell daemon holds. The place
 * and its coordinates never reach the log.
 */
public final class VoiceMapReceiver extends BroadcastReceiver {

    public static final String ACTION = "com.overdrive.app.VOICE_NAVIGATE";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_LAT = "lat";
    public static final String EXTRA_LNG = "lng";
    public static final int RESULT_STARTED = 1;
    public static final int RESULT_FAILED = 2;
    private static final int MAX_NAME_CHARS = 200;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) {
            setResultCode(RESULT_FAILED);
            return;
        }
        try {
            String name = decodeName(intent.getStringExtra(EXTRA_NAME));
            if (name.isEmpty()) {
                setResultCode(RESULT_FAILED);
                return;
            }
            double lat = parse(intent.getStringExtra(EXTRA_LAT));
            double lng = parse(intent.getStringExtra(EXTRA_LNG));
            if (!validPoint(lat, lng)) {
                setResultCode(RESULT_FAILED);
                return;
            }
            boolean started = TripBriefingLauncher.start(context, TripBriefingAsk.APP_OVERDRIVE,
                    name, lat, lng);
            setResultCode(started ? RESULT_STARTED : RESULT_FAILED);
        } catch (Throwable t) {
            setResultCode(RESULT_FAILED);
        }
    }

    /** URL-decoded, trimmed and capped; empty (or null) when the extra is missing or blank. */
    private static String decodeName(String raw) {
        if (raw == null) return "";
        String name;
        try {
            name = URLDecoder.decode(raw, "UTF-8");
        } catch (Exception e) {
            return "";
        }
        name = name.trim();
        return name.length() > MAX_NAME_CHARS ? name.substring(0, MAX_NAME_CHARS) : name;
    }

    private static double parse(String raw) {
        try {
            return Double.parseDouble(raw);
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    /** A usable point: finite, within the earth, and not the null 0,0 fix. */
    static boolean validPoint(double lat, double lng) {
        return Double.isFinite(lat) && Double.isFinite(lng)
                && Math.abs(lat) <= 90.0 && Math.abs(lng) <= 180.0
                && !(lat == 0.0 && lng == 0.0);
    }
}
