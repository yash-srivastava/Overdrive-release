package com.overdrive.app.remoteaccess;

import com.overdrive.app.remote.RemoteDevViewBridgeAuth;

import org.json.JSONObject;

import java.util.UUID;

/** App side of {@link KeyFobDaemonReceiver}: one signed loopback exchange per call. */
final class KeyFobReceiverRelay {
    private KeyFobReceiverRelay() {}

    /** Leases (wanted) or releases the daemon receiver; returns its state and newer frames. */
    static JSONObject exchange(boolean wanted, long revision, long receiverGeneration,
                               long afterSequence) throws Exception {
        String requestId = UUID.randomUUID().toString();
        JSONObject request = new JSONObject().put("command", "remoteAccessKeyFobReceiverRequest")
                .put("requestId", requestId).put("revision", revision).put("wanted", wanted)
                .put("receiverGeneration", receiverGeneration).put("afterSequence", afterSequence);
        String response = DiLink5DaemonPowerReader.exchange(RemoteDevViewBridgeAuth.sign(request));
        return receiver(RemoteDevViewBridgeAuth.verify(response).request, requestId, revision);
    }

    static JSONObject receiver(JSONObject payload, String requestId, long revision) throws Exception {
        if (payload == null || !"remoteAccessKeyFobReceiverResponse".equals(payload.opt("command"))
                || !requestId.equals(payload.opt("requestId"))
                || payload.optLong("revision", -1L) != revision
                || !(payload.opt("receiver") instanceof JSONObject))
            throw new SecurityException("Key fob receiver response does not match");
        if (!Boolean.TRUE.equals(payload.opt("success")))
            throw new IllegalStateException("registration_failed");
        return payload.getJSONObject("receiver");
    }
}
