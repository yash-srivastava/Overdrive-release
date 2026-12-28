package com.overdrive.app.byd;

/**
 * The last things this process sent to the car, for a log line that has to say what came before something the car did
 * by itself. Kept as numbers: text is only made when a line needs it.
 */
public final class CarWrites {
    public static final CarWrites SENT = new CarWrites();

    static final int KEPT = 12;
    private static final int SHOWN_ARGS = 4;

    private static final class Entry {
        String name;
        int feature;
        long at;
        int times;
        int count;
        final int[] args = new int[SHOWN_ARGS];

        boolean is(String n, int f) {
            return feature == f && (n == null ? name == null : n.equals(name));
        }
    }

    private final Entry[] entries = new Entry[KEPT];

    /** The clock of the ages, ms. */
    static long clock() {
        return System.nanoTime() / 1_000_000L;
    }

    /** A named SDK method was called; one that only reads isn't kept. */
    void method(String name, int... args) {
        if (name.startsWith("get") || name.startsWith("is") || name.startsWith("has")) return;
        note(name, 0, clock(), args);
    }

    /** A value was set by its feature id. */
    void feature(int id, int... values) {
        note(null, id, clock(), values);
    }

    /** Something else was sent. */
    public void other(String what) {
        note(what, 0, clock());
    }

    /** One that is sent again and again takes one place. */
    synchronized void note(String name, int feature, long now, int... args) {
        int at = 0;
        while (at < KEPT - 1 && entries[at] != null && !entries[at].is(name, feature)) at++;
        Entry e = entries[at];
        if (e == null) e = new Entry();
        if (!e.is(name, feature)) {
            e.name = name;
            e.feature = feature;
            e.times = 0;
        }
        e.at = now;
        e.times++;
        e.count = args.length;
        System.arraycopy(args, 0, e.args, 0, Math.min(args.length, SHOWN_ARGS));
        System.arraycopy(entries, 0, entries, 1, at);
        entries[0] = e;
    }

    /** What was sent within the last {@code ms}, the newest first. */
    synchronized String since(long ms, long now) {
        StringBuilder b = new StringBuilder();
        for (Entry e : entries) {
            if (e == null || now - e.at > ms) break;
            if (b.length() > 0) b.append(", ");
            b.append(e.name != null ? e.name : "0x" + Integer.toHexString(e.feature).toUpperCase(java.util.Locale.ROOT));
            for (int i = 0; i < Math.min(e.count, SHOWN_ARGS); i++) b.append(i == 0 ? '(' : ' ').append(e.args[i]);
            if (e.count > SHOWN_ARGS) b.append(" ..");
            if (e.count > 0) b.append(')');
            if (e.times > 1) b.append(" x").append(e.times);
            b.append(' ').append((now - e.at) / 1000).append(" s before");
        }
        return b.length() == 0 ? "nothing" : b.toString();
    }
}
