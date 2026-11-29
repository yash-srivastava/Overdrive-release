package com.overdrive.app.util;

/** Shared shell snippets for safely stopping processes by command-line pattern. */
public final class ShellProcessScripts {

    private ShellProcessScripts() {}

    /**
     * Build a ps+awk+kill snippet that excludes the calling shell's PID.
     * Patterns are inserted into a single-quoted grep argument and must be static.
     */
    public static String psAwkKill(String pattern) {
        return "MY_PID=$$; ps -A -o PID,ARGS | grep -F '" + pattern + "' | grep -v grep "
                + "| awk '{print $1}' | while read pid; do "
                + "if [ \"$pid\" != \"$MY_PID\" ]; then kill -9 $pid 2>/dev/null; fi; done";
    }

    /** Newline-terminated form for multi-line shell scripts. */
    public static String psAwkKillLine(String pattern) {
        return psAwkKill(pattern) + "\n";
    }
}
