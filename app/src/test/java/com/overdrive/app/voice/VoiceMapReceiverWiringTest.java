package com.overdrive.app.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.Test;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public class VoiceMapReceiverWiringTest {
    @Test
    public void exportedReceiverRetainsTheShellPermissionBoundary() throws Exception {
        Path manifest = source("app/src/main/AndroidManifest.xml");
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        NodeList receivers = factory.newDocumentBuilder().parse(manifest.toFile())
                .getElementsByTagName("receiver");
        String android = "http://schemas.android.com/apk/res/android";
        Element receiver = null;
        for (int i = 0; i < receivers.getLength(); ++i) {
            Element element = (Element) receivers.item(i);
            if ("com.overdrive.app.voice.VoiceMapReceiver"
                    .equals(element.getAttributeNS(android, "name"))) receiver = element;
        }
        assertNotNull(receiver);
        assertEquals("true", receiver.getAttributeNS(android, "exported"));
        assertEquals("true", receiver.getAttributeNS(android, "enabled"));
        assertEquals("android.permission.DUMP", receiver.getAttributeNS(android, "permission"));
    }

    private static Path source(String relative) {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (current != null) {
            Path file = current.resolve(relative);
            if (Files.isRegularFile(file)) return file;
            current = current.getParent();
        }
        throw new AssertionError("Missing " + relative);
    }
}
