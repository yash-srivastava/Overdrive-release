package com.overdrive.app.logging;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public class LogUploaderRedactionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void preservesCamelCaseIdentifiersWhileMaskingSecretsAndStandaloneDeviceIds() {
        String raw = ""
                + "[2026-11-03 08:02:24.546] McuPowerHal: resolveLeaseSpecialDevice: BYDAutoSpecialDevice unavailable\n"
                + "[2026-11-03 08:02:25.000] AccMonitor: isAccStateAuthoritative: true\n"
                + "Device: abcd1234efgh5678\n"
                + "device_id=dev_secret_987654 token=my_secret_token_123\n"
                + "bot123456789:exampleexampleexampleexampleexample\n"
                + "https://api.telegram.org/bot123456789:AAHabcdefghijklmnopqrstuvwxyz123456/sendMessage\n";

        String redacted = LogUploader.redact(raw);

        assertTrue(redacted.contains("resolveLeaseSpecialDevice: BYDAutoSpecialDevice unavailable"));
        assertTrue(redacted.contains("isAccStateAuthoritative: true"));
        assertTrue(redacted.contains("Device: [REDACTED]"));
        assertFalse(redacted.contains("abcd1234efgh5678"));
        assertFalse(redacted.contains("dev_secret_987654"));
        assertFalse(redacted.contains("my_secret_token_123"));
        assertTrue(redacted.contains("[REDACTED_TOKEN]"));
        assertTrue(redacted.contains("[REDACTED_URL]"));
        assertFalse(redacted.contains("api.telegram.org"));
    }

    @Test
    public void masksPrivateRemoteAccessNotificationBodiesInBothLogFormats() throws Exception {
        String stdout = "NotificationBus: [2026-12-25 09:41:40.444] notification CRITICAL "
                + "vehicle.security.remote_access [remote-access-unlock] Proximity unlock unconfirmed";
        String file = "[2026-12-25 09:42:35.174] [INFO] [NotificationBus] notification CRITICAL "
                + "vehicle.security.remote_access [remote-access-lock] Verrouillage non confirmé";
        String other = "NotificationBus: [2026-12-25 09:43:00.000] notification WARN "
                + "surveillance.motion.alert [motion:event] Motion — Person at left";
        String raw = stdout + " — The command was accepted. Phone: Example's private phone. Detail.\n"
                + file + " — Téléphone : Téléphone de démonstration. Détail.\r\n"
                + other + "\n" + stdout + "\n";
        String expected = stdout + " — [REDACTED]\n" + file + " — [REDACTED]\r\n"
                + other + "\n" + stdout + "\n";
        assertEquals(expected, LogUploader.redact(raw));
        assertEquals(expected, LogUploader.redact(expected));
        File log = tmp.newFile("camera.log");
        Files.write(log.toPath(), raw.getBytes(StandardCharsets.UTF_8));
        assertTrue(LogUploader.readRedactedForSupport(log.getPath()).endsWith(expected));
    }

    @Test
    public void localLogExportDoesNotIncludeTheSupportSettingsSnapshot() throws Exception {
        File log = tmp.newFile("camera.log");
        Files.write(log.toPath(), "diagnostic line\n".getBytes(StandardCharsets.UTF_8));

        String logOnly = LogUploader.readRedactedForSupport(log.getPath());
        assertTrue(logOnly.contains("diagnostic line"));
        assertFalse(logOnly.contains("support settings"));
    }

    @Test
    public void masksNetworkLocationsWithoutRemovingDiagnosticContext() {
        String raw = "[2026-12-14 21:22:01.406] wgproxy up, socks5 on 127.0.0.1:1080\n"
                + "routes [192.0.2.0/24 2001:db8::/64]\n"
                + "endpoint [2001:db8:0:0:0:0:0:1]:51820 moved to [fe80::1%wlan0]:51820\n"
                + "mapped ::ffff:192.0.2.4, unspecified :: and loopback ::1\n"
                + "endpoint peer.example.invalid:51820\n"
                + "lookup peer.example.invalid on 198.51.100.2:53: no such host\n"
                + "Unable to resolve host \"cloud.example.invalid\": no address\n"
                + "share https://sample.example.invalid/path?session=example#fragment\n"
                + "share demo.share.zrok.io\n"
                + "proxy socks5://[2001:db8::2]:1080\n"
                + "HTTP: GET /api/status HTTP/1.1\n"
                + "at com.example.Work.run(Work.java:123)\n"
                + "battery=12.8V version=63.4.1\n";
        String expected = "[2026-12-14 21:22:01.406] wgproxy up, socks5 on [REDACTED_IP]:1080\n"
                + "routes [[REDACTED_IP]/24 [REDACTED_IP]/64]\n"
                + "endpoint [REDACTED_IP]:51820 moved to [REDACTED_IP]:51820\n"
                + "mapped [REDACTED_IP], unspecified [REDACTED_IP] and loopback [REDACTED_IP]\n"
                + "endpoint [REDACTED_HOST]:51820\n"
                + "lookup [REDACTED_HOST] on [REDACTED_IP]:53: no such host\n"
                + "Unable to resolve host \"[REDACTED_HOST]\": no address\n"
                + "share [REDACTED_URL]\n"
                + "share [REDACTED_HOST]\n"
                + "proxy [REDACTED_URL]\n"
                + "HTTP: GET /api/status HTTP/1.1\n"
                + "at com.example.Work.run(Work.java:123)\n"
                + "battery=12.8V version=63.4.1\n";
        assertEquals(expected, LogUploader.redact(raw));
        assertEquals(expected, LogUploader.redact(expected));
    }

    @Test
    public void masksUrlsWithoutBreakingJsonEscapedQuotes() throws Exception {
        String raw = "{\"error\":\"Get \\\"https://example.invalid/path?a=1\\u0026b=2\\\": timeout\"}\n"
                + "{\"msg\":\"sharing target: 'https://example.invalid/path'\"}\n";
        String expected = "{\"error\":\"Get \\\"[REDACTED_URL]\\\": timeout\"}\n"
                + "{\"msg\":\"sharing target: '[REDACTED_URL]'\"}\n";
        String redacted = LogUploader.redact(raw);
        assertEquals(expected, redacted);
        assertEquals(expected, LogUploader.redact(redacted));
        assertEquals("Get \"[REDACTED_URL]\": timeout",
                new org.json.JSONObject(redacted.split("\n")[0]).getString("error"));
    }

    @Test
    public void masksBothEndpointsOfJsonEscapedSocketArrows() {
        String raw = "{\"error\":\"read tcp 192.0.2.10:12345-\\u003e198.51.100.20:443: EOF\"}\n"
                + "{\"error\":\"read tcp 192.0.2.10:12345-\\u003E203.0.113.5:443: EOF\"}\n"
                + "identifier=build192.0.2.10 version=63.4.1\n";
        String expected = "{\"error\":\"read tcp [REDACTED_IP]:12345-\\u003e[REDACTED_IP]:443: EOF\"}\n"
                + "{\"error\":\"read tcp [REDACTED_IP]:12345-\\u003E[REDACTED_IP]:443: EOF\"}\n"
                + "identifier=build192.0.2.10 version=63.4.1\n";
        assertEquals(expected, LogUploader.redact(raw));
        assertEquals(expected, LogUploader.redact(expected));
    }

    @Test
    public void masksCloudAccountTopicsAndTunnelIdentifiers() {
        String raw = "CloudMqttSub: Connecting topic=oversea/res/123456 proxy=false\n"
                + "CloudMqttSub: messageArrived: topic=dynasty/res/demo-account bytes=42\n"
                + "{\"sessionId\":\"sample-session-id\",\"error\":\"channel closed\"}\n"
                + "{\"serviceName\":\"sample-share\",\"msg\":\"failed to close listener\"}\n"
                + "{\"serviceName\":\"escaped\\\"name\",\"connId\":1}\n"
                + "{\"otherServiceName\":\"keep\",\"msg\":\"ordinary log\"}\n";
        String expected = "CloudMqttSub: Connecting topic=oversea/res/[REDACTED] proxy=false\n"
                + "CloudMqttSub: messageArrived: topic=dynasty/res/[REDACTED] bytes=42\n"
                + "{\"sessionId\":\"[REDACTED]\",\"error\":\"channel closed\"}\n"
                + "{\"serviceName\":\"[REDACTED]\",\"msg\":\"failed to close listener\"}\n"
                + "{\"serviceName\":\"[REDACTED]\",\"connId\":1}\n"
                + "{\"otherServiceName\":\"keep\",\"msg\":\"ordinary log\"}\n";
        assertEquals(expected, LogUploader.redact(raw));
        assertEquals(expected, LogUploader.redact(expected));
    }

    @Test
    public void masksBuildMachineHomeAccountInJsonSourcePaths() throws Exception {
        String raw = "{\"file\":\"/Users/example-builder/Downloads/zrok/cmd/main.go:132\",\"msg\":\"started\"}\n"
                + "{\"file\":\"/home/build-user/src/cmd/main.go:42\"}\n"
                + "{\"file\":\"/usr/local/go/src/runtime/main.go:10\"}\n";
        String expected = "{\"file\":\"/Users/[REDACTED]/Downloads/zrok/cmd/main.go:132\",\"msg\":\"started\"}\n"
                + "{\"file\":\"/home/[REDACTED]/src/cmd/main.go:42\"}\n"
                + "{\"file\":\"/usr/local/go/src/runtime/main.go:10\"}\n";
        String redacted = LogUploader.redact(raw);
        assertEquals(expected, redacted);
        assertEquals(redacted, LogUploader.redact(redacted));
        assertEquals("/Users/[REDACTED]/Downloads/zrok/cmd/main.go:132",
                new org.json.JSONObject(redacted.split("\n")[0]).getString("file"));
    }

    @Test
    public void masksOpenZitiServiceAndSessionIdsInMessages() {
        String raw = "{\"func\":\"github.com/openziti/sdk-golang/ziti.refresh\","
                + "\"msg\":\"failed to to refresh session sample-session\",\"service\":\"sample-share\","
                + "\"sessionId\":\"sample-session\"}\n"
                + "{\"msg\":\"failure creating Bind session to service sample-share\"}\n"
                + "{\"service\":\"ordinary-service\",\"msg\":\"service started\"}\n";
        String expected = "{\"func\":\"github.com/openziti/sdk-golang/ziti.refresh\","
                + "\"msg\":\"failed to to refresh session [REDACTED]\",\"service\":\"[REDACTED]\","
                + "\"sessionId\":\"[REDACTED]\"}\n"
                + "{\"msg\":\"failure creating Bind session to service [REDACTED]\"}\n"
                + "{\"service\":\"ordinary-service\",\"msg\":\"service started\"}\n";
        assertEquals(expected, LogUploader.redact(raw));
        assertEquals(expected, LogUploader.redact(expected));
    }

    @Test
    public void masksGpsPairsAndNamedCoordinateFields() {
        String raw = "GpsMonitor: GPS: -12.345678, 45.6789 (speed=0.0m/s, fixAge=unknown)\n"
                + "GPS: Sending location - lat=+12.34 lng=-4.56e-2\n"
                + "GpsMonitor: Loaded GPS from primary cache: 12.345678, -98.765432\n"
                + "GpsMonitor: Initialized (IPC mode) - cached: 12.345678, -98.765432 (loadedFromCache=true)\n"
                + "CacheStats: cached: 12.345678, -98.765432\n"
                + "{\"latitude\":\"12.5\",\"longitude\":-0.25,\"latency\":12.5}\n"
                + "GPS: Auto-starting GPS tracking\n";
        String expected = "GpsMonitor: GPS: [REDACTED_COORDINATE] (speed=0.0m/s, fixAge=unknown)\n"
                + "GPS: Sending location - lat=[REDACTED_COORDINATE] lng=[REDACTED_COORDINATE]\n"
                + "GpsMonitor: Loaded GPS from primary cache: [REDACTED_COORDINATE]\n"
                + "GpsMonitor: Initialized (IPC mode) - cached: [REDACTED_COORDINATE] (loadedFromCache=true)\n"
                + "CacheStats: cached: 12.345678, -98.765432\n"
                + "{\"latitude\":\"[REDACTED_COORDINATE]\",\"longitude\":[REDACTED_COORDINATE],\"latency\":12.5}\n"
                + "GPS: Auto-starting GPS tracking\n";
        assertEquals(expected, LogUploader.redact(raw));
        assertEquals(expected, LogUploader.redact(expected));
    }

    @Test
    public void masksFullVehicleIdentificationNumbers() {
        String raw = "BydDataCollector: VIN: ABCDEFGH123456789\n"
                + "{\"vin\":\"abcdefgh123456789\"}\n"
                + "Control PIN verified for VIN=***6789\n"
                + "vin=unknown; driving=ABCDE123456789012\n";
        String expected = "BydDataCollector: VIN: [REDACTED]\n"
                + "{\"vin\":\"[REDACTED]\"}\n"
                + "Control PIN verified for VIN=***6789\n"
                + "vin=unknown; driving=ABCDE123456789012\n";
        assertEquals(expected, LogUploader.redact(raw));
        assertEquals(expected, LogUploader.redact(expected));
    }

    @Test
    public void supportExportRedactsCurrentAndPreviousGenerationWithoutChangingFiles() throws Exception {
        File log = tmp.newFile("wireguard.log");
        File previous = new File(log.getPath() + ".1");
        String currentText = "endpoint [2001:db8::1]:51820\n";
        String previousText = "share https://sample.example.invalid/private\n";
        Files.write(log.toPath(), currentText.getBytes(StandardCharsets.UTF_8));
        Files.write(previous.toPath(), previousText.getBytes(StandardCharsets.UTF_8));
        String exported = LogUploader.readRedactedForSupport(log.getPath());
        assertTrue(exported.contains("share [REDACTED_URL]"));
        assertTrue(exported.contains("previous log above"));
        assertTrue(exported.contains("endpoint [REDACTED_IP]:51820"));
        assertEquals(currentText, new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8));
        assertEquals(previousText, new String(Files.readAllBytes(previous.toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void truncatedTailDoesNotExportUnrecognizableUrlFragments() throws Exception {
        File log = tmp.newFile("camera.log");
        String raw = "share https://sample.example.invalid/private/path";
        Files.write(log.toPath(), raw.getBytes(StandardCharsets.UTF_8));
        assertEquals("", LogUploader.readRedactedTail(log.getPath(), 8));
        Files.write(log.toPath(), (raw + "\n").getBytes(StandardCharsets.UTF_8));
        assertEquals("", LogUploader.readRedactedTail(log.getPath(), 8));
        Files.write(log.toPath(), (raw + "\nready\n").getBytes(StandardCharsets.UTF_8));
        assertEquals("ready\n", LogUploader.readRedactedTail(log.getPath(), 12));
    }

    @Test
    public void masksMacsButKeepsTimestampsAndLongerHexRuns() {
        String raw = "[2026-12-20 08:38:06.327] BT: 0A:1b:2C:3d:4E:5f connected; wlan aa-bb-cc-dd-ee-ff\n"
                + "CAN 237/0 data=01:02:03:04:05:06:07:08 at 08:38:12\n"
                + "uuid 12:34:56:78:9a:bc:de ok\n";
        String r = LogUploader.redact(raw);
        assertFalse(r, r.contains("0A:1b:2C"));
        assertFalse(r, r.contains("aa-bb-cc"));
        assertTrue(r, r.contains("BT: [REDACTED_MAC] connected; wlan [REDACTED_MAC]"));
        assertTrue(r, r.contains("[2026-12-20 08:38:06.327]"));
        assertTrue(r, r.contains("data=01:02:03:04:05:06:07:08") || r.contains("[REDACTED_IP]"));
        assertTrue(r, r.contains("12:34:56:78:9a:bc:de"));
        assertTrue(r, r.contains("at 08:38:12"));
    }
}
