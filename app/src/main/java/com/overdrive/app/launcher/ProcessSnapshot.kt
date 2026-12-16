package com.overdrive.app.launcher

/**
 * One `ps -A -o PID,ETIME,ARGS` table, read once per status tick. Each query answers exactly what the
 * per-launcher command named in its KDoc printed, so one table replaces those commands.
 *
 * Toybox ARGS is the command line with argv[0]'s path removed, so a row's first word is the NAME column
 * that bare `ps -A` and pidof match on. Needles are plain words: they cannot match USER, PID, ETIME or WCHAN.
 */
class ProcessSnapshot private constructor(val rows: List<Row>) {

    data class Row(val pid: Int, val etime: String, val args: String) {
        val name: String get() = args.substringBefore(' ')
    }

    /** `ps -A | grep <needle> | grep -v grep` printed a line (bare `ps -A` ends with NAME). */
    fun nameMatches(needle: String): Boolean = rows.any { it.name.contains(needle) && !it.name.contains("grep") }

    /** `ps -A -o ARGS | grep <needle> | grep -v grep` printed a line. */
    fun argsMatch(needle: String): Boolean = rows.any { it.args.contains(needle) && !it.args.contains("grep") }

    /**
     * PIDs printed by `pidof <name> || ps -A | grep <name> | grep -v grep | awk '{print $2}'`. Pidof matches
     * NAME as in toybox 0.8.6; 0.8.0's also matched the kernel name, e.g. a zombie "[name]" beside a live one.
     */
    fun pidofOrPs(name: String): List<Int> =
        rows.filter { it.name == name }
            .ifEmpty { rows.filter { it.name.contains(name) && !it.name.contains("grep") } }
            .map { it.pid }

    /**
     * ETIME printed by `ps -eo etime,args | grep <needle> | grep -v grep | sort -t: -k1 -rn | head -1`: the
     * largest leading number, then the larger right-aligned line (longer ETIME, then its text, then ARGS).
     */
    fun uptimeOf(needle: String): String? =
        rows.filter { it.args.contains(needle) && !it.args.contains("grep") }
            .maxWithOrNull(compareBy<Row>({ leadingNumber(it.etime) }, { it.etime.length }, { it.etime }, { it.args }))
            ?.etime

    /** Rows printed by `ps -eo pid,etime,args | grep -E 'a|b' | grep -v grep`, in ps order. */
    fun matching(needles: List<String>): List<Row> =
        rows.filter { row -> needles.any { row.args.contains(it) } && !row.args.contains("grep") }

    companion object {
        const val COMMAND = "ps -A -o PID,ETIME,ARGS"

        private val WHITESPACE = Regex("\\s+")

        /** Null when no process row parsed, e.g. a failed or unsupported `ps`. */
        @JvmStatic
        fun parse(output: String): ProcessSnapshot? {
            val rows = output.lineSequence().mapNotNull { line ->
                // Same split as getSubprocesses' parser; the header and blank lines have no numeric PID.
                val parts = line.trim().split(WHITESPACE, limit = 3)
                val pid = parts[0].toIntOrNull()
                if (parts.size < 3 || pid == null) null else Row(pid, parts[1], parts[2])
            }.toList()
            return if (rows.isEmpty()) null else ProcessSnapshot(rows)
        }

        private fun leadingNumber(etime: String): Long =
            etime.takeWhile { it.isDigit() }.toLongOrNull() ?: 0L
    }
}
