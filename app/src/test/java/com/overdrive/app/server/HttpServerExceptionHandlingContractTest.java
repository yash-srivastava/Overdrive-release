package com.overdrive.app.server;

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

public class HttpServerExceptionHandlingContractTest {

    @Test
    public void unhandledHandlerExceptionEmitsJsonErrorBeforeClose() throws IOException {
        String source = read("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        int headCatch = source.indexOf("catch (HttpRequestHead.HeadException e)");
        assertTrue(headCatch > 0);
        int catchBlock = source.indexOf("} catch (Exception e) {", headCatch);
        assertTrue(catchBlock > headCatch);
        String tail = source.substring(catchBlock, catchBlock + 600);
        assertTrue(tail.contains("marked.status() < 0"));
        assertTrue(tail.contains("HttpResponse.sendJsonError"));
    }

    @Test
    public void confirmedResponseDisconnectSkipsErrorReplyButStillRunsCleanup() throws IOException {
        String source = read("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        int disconnect = source.indexOf("responseBuffer.isPeerDisconnect(e)");
        int ordinaryError = source.indexOf("CameraDaemon.log(\"HTTP error: ", disconnect);
        assertTrue(disconnect > 0 && ordinaryError > disconnect);
        String branch = source.substring(disconnect, ordinaryError);
        assertTrue(branch.contains("Level.DEBUG"));
        assertTrue(branch.contains("return;"));
        assertTrue(branch.contains("DebugTrace.httpDisconnected(trace)"));
        int handler = source.lastIndexOf("} catch (Exception e) {", disconnect);
        int assignment = source.indexOf("traceError = e;", handler);
        assertTrue(assignment > source.indexOf("return;", disconnect) && assignment < ordinaryError);
        int cleanup = source.indexOf("} finally {", ordinaryError);
        assertTrue(cleanup > ordinaryError);
        assertTrue(source.substring(cleanup, cleanup + 900).contains("client.close()"));
    }

    @Test
    public void impactStatusPostGuardsJsonParsing() throws IOException {
        String source = read(
                "app/src/main/java/com/overdrive/app/server/SurveillanceApiHandler.java");
        int block = source.indexOf("/api/surveillance/impact/status");
        assertTrue(block > 0);
        String section = source.substring(block, block + 800);
        assertTrue(section.contains("Invalid JSON"));
        assertTrue(section.contains("catch (Exception"));
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6; depth++) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
            if (current == null) break;
        }
        throw new IOException("Could not locate " + relativePath);
    }
}