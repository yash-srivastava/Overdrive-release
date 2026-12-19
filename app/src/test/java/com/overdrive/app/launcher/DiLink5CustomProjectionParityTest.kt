package com.overdrive.app.launcher

import com.overdrive.app.launcher.dilink5.cluster.DiLink5ProjectionConfig
import com.overdrive.app.launcher.dilink5.cluster.DiLink5ProjectionConfig.Transport
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DiLink5CustomProjectionParityTest {
    private val cast = File("src/main/java/com/overdrive/app/launcher/DiLink5ClusterCast.kt").readText()

    @Test fun customLaunchUsesTheNormalTransportAndTargetSelection() {
        // The selectors themselves already worked in 63.3.2. Its custom launch bypassed
        // them at these three call sites, so exercising the selectors alone misses the bug.
        val start = method("startSession")
        val mini = start.substringAfter("val factoryMiniMap =").substringBefore("val projectionTarget")
        assertTrue(mini.contains("Transport.FACTORY_MINI"))
        assertFalse(mini.contains("SessionKind.CUSTOM"))
        val fallback = start.substringBefore("shouldFallbackToHostedAfterDirectFailure(")
            .substringAfterLast("if (")
        assertTrue(start.contains("shouldFallbackToHostedAfterDirectFailure("))
        assertFalse(fallback.contains("SessionKind.CUSTOM"))

        val resolve = method("enableAndAwaitProjectionDisplay")
        assertTrue(resolve.contains("configureProjectionTarget("))
        assertFalse(resolve.contains("directOnly"))
        val transport = method("configureProjectionTarget")
        assertTrue(transport.contains("config.initialTransport(appDisplayVisible)"))
        assertFalse(transport.contains("directOnly"))
        assertTrue(resolve.substringAfter("val preferFull =").lineSequence().first()
            .contains("config.target == DiLink5ProjectionConfig.Target.FULL"))
        val remembered = resolve.substringAfter("val preferredName =").substringBefore("val reclaimed =")
        assertTrue(remembered.contains("readSharedDisplayPreference()"))
        assertFalse(remembered.contains("SessionKind.CUSTOM"))
    }

    @Test fun recordedStandardAndFullTargetsRespectSavedChoicesAtEachTransport() {
        val standard = "shared_fission_bg_XDJAScreenProjection_1"
        val full = "shared_fission_bg_XDJAScreenProjection_0"
        val names = listOf(full, standard)
        for (transport in Transport.entries) {
            for (target in DiLink5ProjectionConfig.Target.entries) {
                val cfg = DiLink5ProjectionConfig.from(JSONObject()
                    .put(DiLink5ProjectionConfig.KEY_TRANSPORT, transport.wire)
                    .put(DiLink5ProjectionConfig.KEY_TARGET, target.wire))
                val preferFull = cfg.target == DiLink5ProjectionConfig.Target.FULL
                if (transport == Transport.FACTORY_MINI) {
                    val records = names.mapIndexed { index, name ->
                        """mOverrideDisplayInfo=DisplayInfo{"$name", displayId ${3 + index}, real 1920 x 660, state ON}"""
                    }
                    assertEquals(DiLink5ProjectionDisplayRef(4, standard, 1920, 660),
                        resolveFactoryMiniMapDisplay(records))
                } else {
                    assertEquals(if (preferFull) full else standard,
                        selectDiLink5ProjectionDisplayName(names, preferFull, requireShared = true))
                }
                assertEquals(if (transport == Transport.HOSTED) Transport.HOSTED else Transport.DIRECT,
                    cfg.initialTransport(appDisplayVisible = true))
                assertEquals(Transport.DIRECT, cfg.initialTransport(appDisplayVisible = false))
                assertEquals(transport == Transport.AUTO, shouldFallbackToHostedAfterDirectFailure(
                    "direct", transport == Transport.AUTO, succeeded = false, definiteFailure = true))
                assertFalse(shouldFallbackToHostedAfterDirectFailure(
                    "direct", transport == Transport.AUTO, succeeded = false, definiteFailure = false))
            }
        }
    }

    @Test fun customLayoutsUseHdmiOnlyThroughTheOptedInSealion7Route() {
        val entry = cast.substringAfter("fun startCustomLayouts(owner: Long): Long {")
            .substringBefore("return startTarget(")
        assertTrue(entry.contains("!supportsCustomLayouts()"))

        val support = cast.substringAfter("fun supportsCustomLayouts(): Boolean")
            .substringBefore("fun startCustomLayouts(")
        assertTrue(support.contains("ClusterTransport.isDiLink5()"))
        assertTrue(support.contains("Sealion7HdmiProjection::isEnabled"))

        val hdmi = method("enableAndAwaitProjectionDisplay")
            .substringAfter("if (ClusterTransport.isAaosHdmi()) {")
            .substringBefore("if (factoryMiniMap)")
        val sealion = hdmi.substringBefore("if (kind == SessionKind.CUSTOM) throw ProjectionFailure(\"custom_layouts_no_hdmi\")")
        assertTrue(sealion.contains("if (Sealion7HdmiProjection.isEnabled(context))"))
        assertTrue(sealion.contains("sealion7Hdmi = true"))
        assertTrue(sealion.contains("return configureHostedProjectionTarget("))
        val factory = hdmi.substringAfter("if (kind == SessionKind.CUSTOM) throw ProjectionFailure(\"custom_layouts_no_hdmi\")", "")
        assertTrue(factory.contains("AaosNavigationPresentation.isOpen("))
        assertTrue(factory.contains("aaosMapArea = true"))
    }

    @Test fun temporaryInstrumentFullIsAcquiredOnlyAfterHostedContentIsVerified() {
        val start = method("startSession")
        val launch = start.indexOf("if (!launch.succeeded)")
        val acquired = start.indexOf("DiLink5InstrumentFullSession.start(")
        val published = start.indexOf("phase = SessionPhase.ACTIVE")
        assertTrue(launch >= 0 && acquired in (launch + 1) until published)
        assertTrue(start.substring(launch, acquired).contains("if (live.sealion7Hdmi)"))
        assertTrue(method("failCurrent").contains("releaseInstrumentMode(live)"))
        assertTrue(method("stopInternal").contains("releaseInstrumentMode(live)"))
        assertTrue(method("recoverAtBootAttempt").contains("recoverInstrumentModeIfIdle()"))
    }

    @Test fun aWindowSessionGoesHostedWithoutASecondSizeRequestOpenOrParkCheck() {
        // Sealion 7: the stage's own window was not composed; the same session moves to the hosted path.
        val entry = cast.substringAfter("fun hostCustomLayoutsOnHdmi(expectedGeneration: Long): Boolean {")
            .substringBefore("\n    }")
        // On the projection worker, so a stop's cleanup (also there) runs after it, never alongside.
        assertTrue(entry.contains("operations.submit<Boolean> { hostWindowSession(expectedGeneration) }"))
        val move = method("hostWindowSession")
        for (never in listOf("raiseSize(", "DiLink5InstrumentFullSession.start(", "mayOpenNow()", "retryOpenAllowed()",
                "isSupportedSelection(", "CarPlayClusterArbiter.start(", "startTarget(", "stopInternal(")) {
            assertFalse("the hosted take-over must not call $never", move.contains(never))
        }
        assertOrdered(move, "it.directWindow && it.sealion7Hdmi", "isLiveSession(it)",
            "configureHostedProjectionTarget(", "if (!isLiveSession(window)) return false", "session = live",
            "watchHdmiPanel(context, live)", "launchAndVerify(target, live.targetDisplayId, expectedGeneration)",
            "restoreForSessionExceptDisplay(", "commitHostedTask(hosted", "commitHostedLeases(hosted",
            "if (!isLiveSession(live)) return false", "withLiveSurfaceGeneration(live.hostedResourceGeneration)",
            "pending = false", "startTaskGuardian(live, target)", "return true")
        // A failure ends the session as a failed start does: instrument restored, hosted display released.
        assertOrdered(move, "catch (t: Throwable)", "if (isCurrent(expectedGeneration, pkg))", "failCurrent(")
        // The hosted placement commits the same ownership as a hosted start.
        val start = method("startSession")
        assertTrue(start.contains("if (activeTarget.transport == \"hosted\") commitHostedTask(activeTarget, pkg, expectedGeneration)"))
        assertTrue(start.contains("if (activeTarget.transport == \"hosted\") commitHostedLeases(activeTarget, expectedGeneration)"))
        // Relaunches are refused only while the session is still the window.
        assertTrue(cast.substringAfter("fun relaunchCustomLayouts(").substringBefore("\n    }").contains("!it.directWindow"))
    }

    private fun assertOrdered(source: String, vararg events: String) {
        var at = -1
        for (event in events) {
            val next = source.indexOf(event, at + 1)
            assertTrue("Expected $event after index $at", next > at)
            at = next
        }
    }

    private fun method(name: String): String {
        val signature = "private fun $name("
        assertTrue("Missing $signature", cast.contains(signature))
        return cast.substringAfter(signature).substringBefore("\n    private fun ")
    }
}
