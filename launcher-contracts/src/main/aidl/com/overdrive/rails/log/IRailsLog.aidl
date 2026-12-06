package com.overdrive.rails.log;

/**
 * Core's "log" rails extension (LogContract.EXTENSION): the OverDrive Launcher's own log lines, written into core's
 * daemon log, the file owners upload for debugging. Only a core that keeps its logs offers it (debug and Braveheart
 * builds); any other answers null for it, and the launcher keeps its lines in logcat. Every call checks that the
 * caller is the launcher, signed like the main app; a refused call does nothing.
 */
interface IRailsLog {
    /** LogContract.VERSION of this core, or 0 when refused. */
    int version();

    /**
     * Writes lines, oldest first, each "L/Tag: message" with L a LogContract level letter. Core keeps the first
     * LogContract.MAX_LINES of them, each cut to LogContract.MAX_LINE_CHARS characters, and drops the rest.
     */
    oneway void write(in String[] lines);
}
