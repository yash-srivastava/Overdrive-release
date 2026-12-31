package com.overdrive.app.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Every snapshot query must give what the old per-launcher command printed, on recorded tables. */
class ProcessSnapshotTest {

    @Test
    fun recordedTablesGiveTheOldCommandsAnswers() {
        val a10 = recorded("a10-recorded.txt")
        val a13 = recorded("a13-recorded.txt")
        assertEquals(listOf("s0", "s1", "s2", "s3", "s4"), a10.keys.toList())
        assertEquals(listOf("s1", "s2", "s4"), a13.keys.toList())
        val cases = a10.mapKeys { "a10 ${it.key}" } + a13.mapKeys { "a13 ${it.key}" }
        for ((name, case) in cases) {
            val snapshot = ProcessSnapshot.parse(case.snapshot)!!
            fun old(key: String) = case.old[key].orEmpty().joinToString("\n")

            // Each old parser, applied to what its command printed.
            assertEquals(name, old("cloudflared").trim().isNotEmpty(), TunnelLauncher.isRunningIn(snapshot))
            val zrok = old("zrok")
            assertEquals(name, zrok.trim().isNotEmpty() && zrok.contains("zrok share"),
                ZrokLauncher.isShareRunningIn(snapshot))
            // Toybox 0.8.0's pidof also matched the zombie 2694 by its kernel name; 0.8.6's does not (a13 s4).
            val pidofZombie = if (name == "a10 s4") " 2694" else ""
            assertEquals(name, TailscaleLauncher.fingerprintOf(old("tailscaled-pids")),
                TailscaleLauncher.fingerprintIn(snapshot)?.plus(pidofZombie))
            assertEquals(name, TailscaleLauncher.fingerprintOf(old("wgproxy-pids")),
                TailscaleLauncher.fingerprintOf(snapshot.pidofOrPs("wgproxy").joinToString(" ")))
            assertEquals(name, old("wgproxy-pids").isNotBlank(), WireGuardLauncher.isRunningIn(snapshot))
            for (needle in listOf("cloudflared tunnel", "zrok share", "tailscaled", "wgproxy")) {
                assertEquals("$name $needle", old("uptime $needle").trim().takeIf { it.contains(":") },
                    snapshot.uptimeOf(needle)?.takeIf { it.contains(":") })
            }
            for (needle in listOf("cloudflared", "zrok", "tailscaled", "wgproxy")) {
                val printed = case.old["subprocesses $needle"].orEmpty().map { line ->
                    val parts = line.trim().split(Regex("\\s+"), limit = 3)
                    Triple(parts[0].toInt(), parts[1], parts[2])
                }
                assertEquals("$name $needle", printed,
                    snapshot.matching(listOf(needle)).map { Triple(it.pid, it.etime, it.args) })
            }
        }
    }

    /** What the device's `sort -t: -k1 -rn | head -1` printed for crafted `ps -eo etime,args` lines. */
    @Test
    fun uptimePicksWhatTheOldSortPicked() {
        val recorded = listOf(
            listOf("16:49", "01:23:45", "1-02:03:04") to "16:49",
            listOf("05:12", "05:13") to "05:13",
            listOf("01:00", "01:23:45", "1-00:00:01") to "1-00:00:01",
            listOf("00:05", "00:30", "00:59:59") to "00:59:59",
            listOf("100-02:03:04", "99-23:59:59") to "100-02:03:04",
            listOf("05:12", "05:12") to "05:12",
            listOf("10:00", "09:59") to "10:00",
            listOf("02:00:00", "02:30") to "02:00:00",
            listOf("1-03:00:00", "1-23:00:00") to "1-23:00:00"
        )
        for ((etimes, picked) in recorded) {
            val table = etimes.mapIndexed { i, etime -> "%5d %11s zrok share %c".format(100 + i, etime, 'a' + i) }
            val snapshot = ProcessSnapshot.parse("  PID     ELAPSED ARGS\n" + table.joinToString("\n"))!!
            assertEquals(etimes.toString(), picked, snapshot.uptimeOf("zrok share"))
        }
    }

    @Test
    fun aTableWithoutProcessRowsIsNoSnapshot() {
        assertNull(ProcessSnapshot.parse(""))
        assertNull(ProcessSnapshot.parse("  PID     ELAPSED ARGS\n"))
        assertNull(ProcessSnapshot.parse("ps: Unknown option 'o'"))
    }

    private class Case(val snapshot: String, val old: Map<String, List<String>>)

    private fun recorded(file: String): Map<String, Case> {
        val text = javaClass.getResourceAsStream("/psnapshot/$file")!!.bufferedReader().readText()
        val sections = LinkedHashMap<String, MutableList<String>>()
        var current: MutableList<String>? = null
        for (line in text.lines()) {
            when {
                line.startsWith("#") -> Unit
                line.startsWith("=== ") -> current = sections.getOrPut(line.removePrefix("=== ")) { mutableListOf() }
                else -> current?.add(line)
            }
        }
        return sections.keys.map { it.substringBefore(' ') }.distinct().associateWith { name ->
            val old = sections["$name old"].orEmpty().filter { it.isNotEmpty() }
                .groupBy({ it.substringBefore(':') }, { it.substringAfter(':') })
            Case(sections.getValue("$name snapshot").joinToString("\n"), old)
        }
    }
}
