package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * The dashboard listener binds 0.0.0.0, which Android turns into the dual-stack [::]: IPv6
 * peers other than ::1 are refused at accept, IPv4 LAN and loopback peers are served as before.
 */
public class HttpServerIpv6PeerTest {

    @Test public void refusesIpv6PeersOtherThanLoopback() throws Exception {
        for (String peer : new String[] {"2001:db8::7", "fe80::1", "fd12:3456::9", "fec0::16:10ff:fe00:0"}) {
            assertTrue(peer, HttpServer.refusesPeer(InetAddress.getByName(peer)));
        }
        for (String peer : new String[] {"::1", "127.0.0.1", "10.0.2.15", "192.168.43.12", "100.64.1.2",
                "::ffff:192.168.43.12"}) {
            // An IPv4-mapped peer is an Inet4Address in Java, as accepted IPv4 clients are.
            assertFalse(peer, HttpServer.refusesPeer(InetAddress.getByName(peer)));
        }
    }

    @Test public void theAcceptLoopRefusesBeforeAWorkerReadsAnything() throws Exception {
        String server = readRepositoryFile("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        int accept = server.indexOf("Socket client = boundSocket.accept();");
        int refuse = server.indexOf("if (refusesPeer(client.getInetAddress())) {", accept);
        int submit = server.indexOf("threadPool.execute(", accept);
        assertTrue(accept > 0 && refuse > accept && submit > refuse);
        String refusal = server.substring(refuse, server.indexOf("continue;", refuse));
        assertTrue(refusal.contains("client.close();"));
    }

    private static String readRepositoryFile(String relative) throws Exception {
        Path path = Paths.get(System.getProperty("user.dir"), relative);
        if (!Files.exists(path)) {
            path = Paths.get(System.getProperty("user.dir")).getParent().resolve(relative);
        }
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
