package com.overdrive.app.remoteaccess;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class PhoneBeaconVerifier {
    private PhoneBeaconVerifier() {}

    // Caller serializes verification and recording the accepted window.
    static Integer verify(byte[] payload, long unixSeconds, Map<Integer, byte[]> keys,
                          Map<Integer, Integer> accepted) {
        if (payload == null || payload.length != 17 || payload[0] != 1) return null;
        ByteBuffer data = ByteBuffer.wrap(payload);
        int id = data.getInt(1);
        byte[] key = keys.get(id);
        if (key == null || key.length != 32) return null;
        int window = data.getInt(5);
        long now = Math.floorDiv(unixSeconds, 30L);
        if (window < now - 1 || window > now + 1
                || window <= accepted.getOrDefault(id, Integer.MIN_VALUE)) return null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(payload, 0, 9);
            return MessageDigest.isEqual(Arrays.copyOf(mac.doFinal(), 8),
                    Arrays.copyOfRange(payload, 9, 17)) ? id : null;
        } catch (GeneralSecurityException unavailable) {
            return null;
        }
    }
}
