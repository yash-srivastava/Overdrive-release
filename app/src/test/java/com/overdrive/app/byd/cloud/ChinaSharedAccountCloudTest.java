package com.overdrive.app.byd.cloud;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.overdrive.app.byd.cloud.crypto.BydCryptoUtils;
import com.overdrive.app.byd.cloud.crypto.EnvelopeCodec;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.Timeout;

/** China host: a car shared with the account asks as identifierType=1, and commands use /control/rc. */
public class ChinaSharedAccountCloudTest {

    private static final String OWNER_ONLY =
            "{\"code\":\"240\",\"message\":\"该功能需要车主认证\",\"respondData\":\"\"}";
    private static final String OK = "{\"code\":\"0\",\"message\":\"SUCCESS\",\"respondData\":\"\"}";

    @Test
    public void sharedListEntryAsksAsSharedForThePinCheck() throws Exception {
        Fixture f = new Fixture("cn", "list-shared");
        f.calls.reply("/app/auth/getAllListByUserId", f.encrypted(
                "{\"diLinkAutoInfoList\":[{\"vin\":\"CNVIN0000000001\",\"energyType\":\"0\","
                        + "\"empowerId\":\"E-7f3a\"}]}"));
        f.calls.reply(BydCloudClient.VERIFY_CONTROL_PASSWORD, OK);

        assertEquals("CNVIN0000000001", f.client.fetchFirstVinAndEnergyType()[0]);
        f.client.verifyControlPassword("CNVIN0000000001");

        List<Sent> verifies = f.calls.sentTo(BydCloudClient.VERIFY_CONTROL_PASSWORD);
        assertEquals(1, verifies.size());
        assertEquals(BydCloudClient.CN_ID_TYPE_SHARED, verifies.get(0).outer.getInt("identifierType"));
        assertEquals("CNVIN0000000001", verifies.get(0).outer.getString("objective"));
    }

    @Test
    public void ownerListEntryKeepsIdentifierTypeZero() throws Exception {
        Fixture f = new Fixture("cn", "list-owner");
        f.calls.reply("/app/auth/getAllListByUserId", f.encrypted(
                "[{\"vin\":\"CNVIN0000000002\",\"energyType\":\"0\",\"empowerId\":\"\"}]"));
        f.calls.reply(BydCloudClient.VERIFY_CONTROL_PASSWORD, OK);

        f.client.fetchFirstVinAndEnergyType();
        f.client.verifyControlPassword("CNVIN0000000002");

        List<Sent> verifies = f.calls.sentTo(BydCloudClient.VERIFY_CONTROL_PASSWORD);
        assertEquals(1, verifies.size());
        assertEquals(BydCloudClient.CN_ID_TYPE_OWNER, verifies.get(0).outer.getInt("identifierType"));
    }

    @Test
    public void ownerOnlyAnswerIsResentOnceAsSharedAndRemembered() throws Exception {
        Fixture f = new Fixture("cn", "resend");
        f.calls.reply(BydCloudClient.VERIFY_CONTROL_PASSWORD, OWNER_ONLY, OK);
        f.calls.reply(BydCloudClient.CN_REMOTE_AWAKE, OK);
        f.calls.reply(BydCloudClient.CN_REMOTE_CONTROL, OK);

        f.client.verifyControlPassword("CNVIN0000000003");

        List<Sent> verifies = f.calls.sentTo(BydCloudClient.VERIFY_CONTROL_PASSWORD);
        assertEquals(2, verifies.size());
        assertEquals(BydCloudClient.CN_ID_TYPE_OWNER, verifies.get(0).outer.getInt("identifierType"));
        assertEquals(BydCloudClient.CN_ID_TYPE_SHARED, verifies.get(1).outer.getInt("identifierType"));
        // The resend is a fresh request with the same PIN.
        assertFalse(verifies.get(0).inner.getString("random").equals(verifies.get(1).inner.getString("random")));
        assertEquals(verifies.get(0).inner.getString("commandPwd"), verifies.get(1).inner.getString("commandPwd"));

        BydCloudClient.CloudCommandResult result = f.client.executeRemoteCommandWithCode(
                "CNVIN0000000003", "FLASHLIGHTNOWHISTLE", null, false);
        assertTrue(result.code + " " + result.message, result.success);
        assertEquals(BydCloudClient.CN_ID_TYPE_SHARED,
                f.calls.sentTo(BydCloudClient.CN_REMOTE_AWAKE).get(0).outer.getInt("identifierType"));
        assertEquals(BydCloudClient.CN_ID_TYPE_SHARED,
                f.calls.sentTo(BydCloudClient.CN_REMOTE_CONTROL).get(0).outer.getInt("identifierType"));
    }

    @Test
    public void refusedAsOwnerAndAsSharedKeepsTheOwnerOnlyAnswer() throws Exception {
        Fixture f = new Fixture("cn", "both-refused");
        f.calls.reply(BydCloudClient.VERIFY_CONTROL_PASSWORD, OWNER_ONLY, OWNER_ONLY, OWNER_ONLY);

        BydCloudClient.ReplyCodeException first = verifyExpectingRefusal(f.client, "CNVIN0000000004");
        assertEquals("240", first.code);
        assertEquals("该功能需要车主认证", first.serverMessage);
        assertEquals(2, f.calls.sentTo(BydCloudClient.VERIFY_CONTROL_PASSWORD).size());

        // Settled for this login: no second resend.
        verifyExpectingRefusal(f.client, "CNVIN0000000004");
        assertEquals(3, f.calls.sentTo(BydCloudClient.VERIFY_CONTROL_PASSWORD).size());
    }

    @Test
    public void wrongPinOnTheSharedResendIsReported() throws Exception {
        Fixture f = new Fixture("cn", "wrong-pin");
        f.calls.reply(BydCloudClient.VERIFY_CONTROL_PASSWORD, OWNER_ONLY,
                "{\"code\":\"16\",\"message\":\"操作密码错误\",\"respondData\":\"\"}");

        BydCloudClient.ReplyCodeException refusal = verifyExpectingRefusal(f.client, "CNVIN0000000005");
        assertEquals("16", refusal.code);
        assertEquals(2, f.calls.sentTo(BydCloudClient.VERIFY_CONTROL_PASSWORD).size());
    }

    @Test
    public void chinaCommandWakesTheCarThenUsesTheRcEndpoints() throws Exception {
        Fixture f = new Fixture("cn", "rc-command");
        f.verified();
        f.calls.reply(BydCloudClient.CN_REMOTE_AWAKE, OK);
        f.calls.reply(BydCloudClient.CN_REMOTE_CONTROL, f.encrypted("\"98765\""));
        f.calls.reply(BydCloudClient.CN_REMOTE_CONTROL_RESULT, f.encrypted("{\"controlState\":1}"));

        BydCloudClient.CloudCommandResult result = f.client.executeRemoteCommandWithCode(
                "CNVIN0000000006", "FLASHLIGHTNOWHISTLE", null, true);

        assertTrue(result.code + " " + result.message, result.success);
        assertEquals(Arrays.asList(BydCloudClient.CN_REMOTE_AWAKE, BydCloudClient.CN_REMOTE_CONTROL,
                BydCloudClient.CN_REMOTE_CONTROL_RESULT), f.calls.paths());
        JSONObject control = f.calls.sentTo(BydCloudClient.CN_REMOTE_CONTROL).get(0).inner;
        assertEquals("FLASHLIGHTNOWHISTLE", control.getString("commandType"));
        assertEquals("1", control.getString("autoType"));
        assertEquals("0", control.getString("asyncControl"));
        assertEquals("app", control.getString("source"));
        assertEquals("3", control.getString("tboxVersion"));
        assertEquals("{}", control.getString("controlParamsMap"));
        assertEquals("PINHASH", control.getString("commandPwd"));
        assertEquals("CNVIN0000000006", control.getString("vin"));
        assertTrue(control.has("deviceName"));
        assertFalse(control.getString("requestSerial").isEmpty());
        JSONObject poll = f.calls.sentTo(BydCloudClient.CN_REMOTE_CONTROL_RESULT).get(0).inner;
        assertEquals("98765", poll.getString("requestSerial"));
        assertEquals("app", poll.getString("source"));
        assertFalse(poll.has("commandPwd"));
    }

    @Test
    public void chinaResultWithoutSerialIsPolledWithTheSentSerial() throws Exception {
        Fixture f = new Fixture("cn", "own-serial");
        f.verified();
        f.calls.reply(BydCloudClient.CN_REMOTE_AWAKE, OK);
        f.calls.reply(BydCloudClient.CN_REMOTE_CONTROL, OK);
        f.calls.reply(BydCloudClient.CN_REMOTE_CONTROL_RESULT,
                f.encrypted("{\"respondData\":{\"controlState\":1}}"));

        BydCloudClient.CloudCommandResult result = f.client.executeRemoteCommandWithCode(
                "CNVIN0000000007", "FLASHLIGHTNOWHISTLE", null, true);
        assertTrue(result.code + " " + result.message, result.success);
        String sent = f.calls.sentTo(BydCloudClient.CN_REMOTE_CONTROL).get(0).inner.getString("requestSerial");
        assertEquals(sent, f.calls.sentTo(BydCloudClient.CN_REMOTE_CONTROL_RESULT).get(0)
                .inner.getString("requestSerial"));
    }

    @Test
    public void overseasCommandKeepsItsEndpointsAndShape() throws Exception {
        Fixture f = new Fixture("eu", "overseas");
        f.verified();
        f.calls.reply("/control/remoteControl", OK);

        BydCloudClient.CloudCommandResult result = f.client.executeRemoteCommandWithCode(
                "EUVIN0000000008", "FLASHLIGHTNOWHISTLE", null, false);
        assertTrue(result.code + " " + result.message, result.success);

        assertEquals(Arrays.asList("/control/remoteControl"), f.calls.paths());
        JSONObject inner = f.calls.sentTo("/control/remoteControl").get(0).inner;
        assertFalse(inner.has("autoType"));
        assertFalse(inner.has("requestSerial"));
        assertFalse(f.calls.sentTo("/control/remoteControl").get(0).outer.has("identifierType"));
    }

    @Test
    public void chinaWithoutAFunctionListAllowsOnlyTheCoreRemoteFunctions() throws Exception {
        Fixture f = new Fixture("cn", "caps");
        f.calls.reply("/app/auth/getAllListByUserId",
                f.encrypted("[{\"vin\":\"CNVIN0000000009\",\"energyType\":\"0\"}]"));
        f.calls.httpError("/vehicle/vehicleswitch/getLatestConfig", 404);

        CloudCapabilities caps = f.client.fetchCloudCapabilities("CNVIN0000000009");

        for (CloudCapabilities.Feature allowed : Arrays.asList(CloudCapabilities.Feature.LOCK,
                CloudCapabilities.Feature.UNLOCK, CloudCapabilities.Feature.FIND_CAR,
                CloudCapabilities.Feature.FLASH_LIGHTS, CloudCapabilities.Feature.CLIMATE)) {
            assertTrue(allowed.name(), caps.supports(allowed));
        }
        for (CloudCapabilities.Feature blocked : Arrays.asList(CloudCapabilities.Feature.TRUNK_OPEN,
                CloudCapabilities.Feature.WINDOWS_OPEN_VENT, CloudCapabilities.Feature.BATTERY_HEAT,
                CloudCapabilities.Feature.SEAT_DRIVER)) {
            assertFalse(blocked.name(), caps.supports(blocked));
        }
    }

    @Test
    public void overseasFunctionListFailureStillFailsClosed() throws Exception {
        Fixture f = new Fixture("eu", "caps-overseas");
        f.calls.reply("/app/account/getAllListByUserId",
                f.encrypted("[{\"vin\":\"EUVIN0000000010\",\"energyType\":\"0\"}]"));
        f.calls.httpError("/vehicle/vehicleswitch/getLatestConfig", 404);
        try {
            f.client.fetchCloudCapabilities("EUVIN0000000010");
            fail("expected the discovery failure");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("404"));
        }
    }

    @Test
    public void chinaShareMarkers() throws Exception {
        assertTrue(BydCloudClient.isSharedCnVehicle(new JSONObject("{\"empowerId\":\"E-7f3a\"}")));
        assertTrue(BydCloudClient.isSharedCnVehicle(new JSONObject("{\"empowerId\":88}")));
        assertTrue(BydCloudClient.isSharedCnVehicle(new JSONObject("{\"empowerType\":-1}")));
        assertFalse(BydCloudClient.isSharedCnVehicle(new JSONObject("{\"empowerId\":\"\"}")));
        assertFalse(BydCloudClient.isSharedCnVehicle(new JSONObject("{\"empowerId\":\"0\"}")));
        assertFalse(BydCloudClient.isSharedCnVehicle(new JSONObject("{\"empowerId\":\"null\"}")));
        assertFalse(BydCloudClient.isSharedCnVehicle(new JSONObject("{\"empowerId\":null}")));
        assertFalse(BydCloudClient.isSharedCnVehicle(new JSONObject("{\"vin\":\"X\"}")));
    }

    private static BydCloudClient.ReplyCodeException verifyExpectingRefusal(
            BydCloudClient client, String vin) throws IOException {
        try {
            client.verifyControlPassword(vin);
        } catch (BydCloudClient.ReplyCodeException refusal) {
            return refusal;
        }
        fail("expected a refusal");
        return null;
    }

    // ── Fixture ─────────────────────────────────────────────────────────

    private static final class Fixture {
        final ScriptedCalls calls;
        final BydCloudClient client;
        final BydCloudSession session;

        Fixture(String region, String userId) throws Exception {
            BydCloudConfig config = config(region);
            IdentityCodec codec = new IdentityCodec();
            session = new BydCloudSession(userId, "sign-" + userId, "encry-" + userId,
                    "cn".equals(region) ? "super-" + userId : "");
            calls = new ScriptedCalls(session.contentKey());
            client = new BydCloudClient(config, codec, new BydCloudTransport(config, codec, calls));
            setField(client, "session", session);
        }

        void verified() throws Exception {
            setField(client, "commandsVerified", true);
        }

        /** A response whose respondData is {@code plain} encrypted with the session key. */
        String encrypted(String plain) throws Exception {
            JSONObject response = new JSONObject();
            response.put("code", "0");
            response.put("message", "SUCCESS");
            response.put("respondData", BydCryptoUtils.aesEncryptHex(plain, session.contentKey()));
            return response.toString();
        }
    }

    private static BydCloudConfig config(String region) throws Exception {
        Constructor<BydCloudConfig> constructor = BydCloudConfig.class.getDeclaredConstructor(
                boolean.class, String.class, String.class, String.class, String.class,
                String.class, String.class, String.class, String.class, String.class,
                boolean.class, String.class);
        constructor.setAccessible(true);
        boolean cn = "cn".equals(region);
        return constructor.newInstance(true, cn ? "13100000000" : "fixture@example.com", "LOGINKEY",
                "SIGNPWD", "PINHASH", "", "", cn ? "CN" : "NL", cn ? "zh" : "en", region, false, "");
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class Sent {
        final String path;
        final JSONObject outer;
        final JSONObject inner;

        Sent(String path, JSONObject outer, JSONObject inner) {
            this.path = path;
            this.outer = outer;
            this.inner = inner;
        }
    }

    /** Answers each endpoint from its own queue (the last answer repeats) and records requests. */
    private static final class ScriptedCalls implements Call.Factory {
        private final String contentKey;
        private final Map<String, Deque<String>> replies = new HashMap<>();
        private final Map<String, Integer> httpErrors = new HashMap<>();
        private final List<Sent> sent = new ArrayList<>();

        ScriptedCalls(String contentKey) {
            this.contentKey = contentKey;
        }

        void reply(String path, String... bodies) {
            replies.put(path, new ArrayDeque<>(Arrays.asList(bodies)));
        }

        void httpError(String path, int status) {
            httpErrors.put(path, status);
        }

        synchronized List<Sent> sentTo(String path) {
            List<Sent> matching = new ArrayList<>();
            for (Sent s : sent) if (s.path.equals(path)) matching.add(s);
            return matching;
        }

        synchronized List<String> paths() {
            List<String> paths = new ArrayList<>();
            for (Sent s : sent) {
                if (!s.path.contains("/getAllListByUserId")) paths.add(s.path);
            }
            return paths;
        }

        @Override public Call newCall(Request request) {
            return new ScriptedCall(request, this);
        }

        synchronized Response answer(Request request) throws IOException {
            String path = request.url().encodedPath();
            Buffer buffer = new Buffer();
            request.body().writeTo(buffer);
            try {
                JSONObject outer = new JSONObject(new JSONObject(buffer.readUtf8()).getString("request"));
                String encryData = outer.optString("encryData", "");
                JSONObject inner = encryData.isEmpty() ? new JSONObject()
                        : new JSONObject(BydCryptoUtils.aesDecryptUtf8(encryData, contentKey));
                sent.add(new Sent(path, outer, inner));
            } catch (Exception e) {
                throw new IOException("Unreadable fixture request for " + path, e);
            }
            Integer status = httpErrors.get(path);
            if (status != null) return response(request, status, "");
            Deque<String> queue = replies.get(path);
            if (queue == null || queue.isEmpty()) {
                throw new IOException("No scripted answer for " + path);
            }
            String body = queue.size() > 1 ? queue.removeFirst() : queue.peekFirst();
            JSONObject wrapped = new JSONObject();
            try {
                wrapped.put("response", body);
            } catch (Exception e) {
                throw new IOException(e);
            }
            return response(request, 200, wrapped.toString());
        }

        private static Response response(Request request, int status, String body) {
            return new Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message(status == 200 ? "OK" : "Error")
                    .body(ResponseBody.create(body, MediaType.parse("application/json")))
                    .build();
        }
    }

    private static final class ScriptedCall implements Call {
        private final Request request;
        private final ScriptedCalls calls;
        private volatile boolean executed;
        private volatile boolean cancelled;

        ScriptedCall(Request request, ScriptedCalls calls) {
            this.request = request;
            this.calls = calls;
        }

        @Override public Request request() { return request; }
        @Override public Response execute() throws IOException {
            executed = true;
            if (cancelled) throw new IOException("cancelled");
            return calls.answer(request);
        }
        @Override public void enqueue(Callback callback) {
            throw new UnsupportedOperationException("Synchronous fixture only");
        }
        @Override public void cancel() { cancelled = true; }
        @Override public boolean isExecuted() { return executed; }
        @Override public boolean isCanceled() { return cancelled; }
        @Override public Timeout timeout() { return new Timeout(); }
        @Override public Call clone() { return new ScriptedCall(request, calls); }
    }

    private static final class IdentityCodec implements EnvelopeCodec {
        @Override public void loadTables(InputStream source) {}
        @Override public boolean isReady() { return true; }
        @Override public String encodeEnvelope(String plaintext) { return plaintext; }
        @Override public String decodeEnvelope(String envelope) { return envelope; }
    }
}
