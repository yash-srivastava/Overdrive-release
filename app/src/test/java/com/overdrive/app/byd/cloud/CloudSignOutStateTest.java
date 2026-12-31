package com.overdrive.app.byd.cloud;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.overdrive.app.byd.cloud.crypto.EnvelopeCodec;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Timeout;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** #1600: a 1002 ("account accessed on another device") pauses the cloud until the user signs in. */
public class CloudSignOutStateTest {

    @Before
    public void setUp() {
        CloudSignOutState.persist = false;
        CloudSignOutState.resetForTest(0L);
    }

    @After
    public void tearDown() {
        CloudSignOutState.resetForTest(0L);
        CloudSignOutState.persist = true;
    }

    @Test
    public void only1002OffTheLoginEndpointCounts() {
        assertTrue(CloudSignOutState.isSignedOutAnswer("/control/remoteControl", "1002"));
        assertTrue(CloudSignOutState.isSignedOutAnswer("/app/emqAuth/getEmqBrokerIp", "1002"));
        assertFalse(CloudSignOutState.isSignedOutAnswer("/app/account/login", "1002"));
        assertFalse(CloudSignOutState.isSignedOutAnswer("/app/auth/login", "1002"));
        assertFalse(CloudSignOutState.isSignedOutAnswer("/control/remoteControl", "1001"));
        assertFalse(CloudSignOutState.isSignedOutAnswer(null, "1002"));
    }

    @Test
    public void noteThenClearAndTheResultPollFlag() {
        CloudSignOutState.noteSignedOutElsewhere("/control/remoteControl");
        assertTrue(CloudSignOutState.isSignedOutElsewhere());
        assertFalse(CloudSignOutState.lastAnswerWasResultPoll());
        CloudSignOutState.noteSignedOutElsewhere("/control/remoteControlResult");
        assertTrue(CloudSignOutState.lastAnswerWasResultPoll());
        CloudSignOutState.clear();
        assertFalse(CloudSignOutState.isSignedOutElsewhere());
    }

    @Test
    public void a1002AnswerPausesTheClientAndNoLoginIsSent() throws Exception {
        CountingCalls calls = new CountingCalls("1002");
        IdentityCodec codec = new IdentityCodec();
        BydCloudConfig config = config();
        BydCloudTransport transport = new BydCloudTransport(config, codec, calls);
        BydCloudClient client = new BydCloudClient(config, codec, transport);
        setField(client, "session", new BydCloudSession("fixture", "sign", "encry"));

        transport.postSecure("/control/remoteControl", new JSONObject());
        assertTrue(CloudSignOutState.isSignedOutElsewhere());
        int sent = calls.created.get();

        try {
            client.ensureSession();
            fail("ensureSession must not sign in while signed out elsewhere");
        } catch (BydCloudClient.SignedOutElsewhereException expected) {
            // refused locally
        }
        try {
            client.login();
            fail("an automatic login must not log the other device out");
        } catch (BydCloudClient.SignedOutElsewhereException expected) {
            // refused locally
        }
        assertTrue("no request after the 1002", calls.created.get() == sent);
    }

    @Test
    public void aFailedSignInAgainStaysSignedOut() throws Exception {
        CloudSignOutState.resetForTest(1L);
        CountingCalls calls = new CountingCalls("1005");
        BydCloudClient client = client(calls);
        try {
            client.signInAgainByUser();
            fail("the login was refused");
        } catch (BydCloudClient.ReplyCodeException expected) {
            // BYD refused the login
        }
        assertTrue("the login was sent", calls.created.get() == 1);
        assertTrue(CloudSignOutState.isSignedOutElsewhere());
        try {
            client.ensureSession();
            fail("the next automatic call must not sign in");
        } catch (BydCloudClient.SignedOutElsewhereException expected) {
            // refused locally
        }
        assertTrue(calls.created.get() == 1);
    }

    @Test
    public void checkingAnotherAccountLeavesTheSavedOneSignedOut() throws Exception {
        CloudSignOutState.resetForTest(1L);
        CountingCalls calls = new CountingCalls("1005");
        try {
            client(calls).loginForSetup();
            fail("the login was refused");
        } catch (BydCloudClient.ReplyCodeException expected) {
            // BYD refused the login
        }
        assertTrue("the pause does not stop the check", calls.created.get() == 1);
        assertTrue(CloudSignOutState.isSignedOutElsewhere());
    }

    private static final String KEY = "00000000000000000000000000000001";

    private static BydCloudClient client(Call.Factory calls) throws Exception {
        IdentityCodec codec = new IdentityCodec();
        BydCloudConfig config = BydCloudConfig.forSetup("fixture", KEY, KEY, KEY, "", "NL", "en", "eu");
        return new BydCloudClient(config, codec, new BydCloudTransport(config, codec, calls));
    }

    @Test
    public void otherCodesDoNotPause() throws Exception {
        CountingCalls calls = new CountingCalls("1005");
        IdentityCodec codec = new IdentityCodec();
        BydCloudTransport transport = new BydCloudTransport(config(), codec, calls);
        transport.postSecure("/control/remoteControl", new JSONObject());
        assertFalse(CloudSignOutState.isSignedOutElsewhere());
    }

    private static BydCloudConfig config() throws Exception {
        Constructor<BydCloudConfig> constructor = BydCloudConfig.class.getDeclaredConstructor(
                boolean.class, String.class, String.class, String.class, String.class,
                String.class, String.class, String.class, String.class, String.class,
                boolean.class, String.class);
        constructor.setAccessible(true);
        return constructor.newInstance(true, "fixture", "", "", "", "",
                "fixture-vin", "NL", "en", "eu", false, "");
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class IdentityCodec implements EnvelopeCodec {
        @Override public void loadTables(InputStream source) {}
        @Override public boolean isReady() { return true; }
        @Override public String encodeEnvelope(String plaintext) { return plaintext; }
        @Override public String decodeEnvelope(String envelope) { return envelope; }
    }

    /** Answers every request with the given BYD code. */
    private static final class CountingCalls implements Call.Factory {
        final AtomicInteger created = new AtomicInteger();
        final String code;

        CountingCalls(String code) { this.code = code; }

        @Override public Call newCall(Request request) {
            created.incrementAndGet();
            return new FixedCall(request, code);
        }
    }

    private static final class FixedCall implements Call {
        final Request request;
        final String code;
        volatile boolean executed;

        FixedCall(Request request, String code) { this.request = request; this.code = code; }

        @Override public Request request() { return request; }
        @Override public Response execute() {
            executed = true;
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(ResponseBody.create("{\"response\":\"{\\\"code\\\":\\\"" + code
                            + "\\\",\\\"message\\\":\\\"fixture\\\"}\"}",
                            MediaType.parse("application/json")))
                    .build();
        }
        @Override public void enqueue(Callback callback) { throw new UnsupportedOperationException(); }
        @Override public void cancel() {}
        @Override public boolean isExecuted() { return executed; }
        @Override public boolean isCanceled() { return false; }
        @Override public Timeout timeout() { return new Timeout(); }
        @Override public Call clone() { return new FixedCall(request, code); }
    }

    @Test
    public void routerSurfacesTheSignedOutMessageAndUiOffersSignInAgain() throws Exception {
        String router = read("app/src/main/java/com/overdrive/app/byd/routing/VehicleCommandRouter.java");
        assertTrue(router.contains("private CloudCallResult runCloudCallUnchecked(final VehicleCommand cmd)"));
        assertTrue(router.contains("msg(\"cloud_signed_out_elsewhere\")"));
        assertFalse(router.contains("Path.CLOUD, msg(\"cloud_failed\"), elapsed, cr.error);"));
        String mqtt = read("app/src/main/java/com/overdrive/app/byd/cloud/BydCloudMqttSubscriber.java");
        assertTrue(mqtt.contains("if (sessionTakenElsewhere()) {"));
        String api = read("app/src/main/java/com/overdrive/app/server/BydCloudApiHandler.java");
        assertTrue(api.contains("\"/api/bydcloud/signin-again\""));
        assertTrue(api.contains("status.put(\"signedOutElsewhere\","));
        String html = read("app/src/main/assets/web/local/byd-cloud.html");
        assertTrue(html.contains("id=\"bydSignedOutBanner\""));
        JSONObject server = new JSONObject(read("app/src/main/assets/server-i18n/en.json"));
        assertTrue(server.getJSONObject("vehicle_control").has("cloud_signed_out_elsewhere"));
        assertTrue(server.getJSONObject("messages").has("bydcloud_signed_in_again"));
        assertTrue(server.getJSONObject("errors").has("bydcloud_signin_again_failed"));
        JSONObject web = new JSONObject(read("app/src/main/assets/web/i18n/en.json"));
        for (String k : new String[] {"signed_out_elsewhere", "sign_in_again", "sign_in_again_confirm",
                "badge_signed_out"}) {
            assertTrue("byd_cloud." + k, web.getJSONObject("byd_cloud").has(k));
        }
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
