package android.os;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * A plain-JVM stand-in for the framework's Parcel, for the rails' parcelables in unit tests (the mockable android.jar
 * only throws). It keeps the native format byte for byte: little-endian, 4-byte ints and floats, 8-byte longs, and
 * strings as writeString16 writes them (a length, UTF-16 units and a terminator, padded to 4 bytes; -1 for null).
 * Reads past the end give 0 and leave the position, as the framework's do. Only what the rails' sections use.
 */
public final class Parcel {
    private byte[] data = new byte[256];
    private int size;
    private int pos;

    private Parcel() {}

    public static Parcel obtain() {
        return new Parcel();
    }

    public void recycle() {
        size = 0;
        pos = 0;
    }

    public int dataSize() {
        return size;
    }

    public int dataPosition() {
        return pos;
    }

    public int dataAvail() {
        return Math.max(0, size - pos);
    }

    public void setDataPosition(int p) {
        if (p < 0) throw new IllegalArgumentException("position " + p);
        pos = p;
    }

    public byte[] marshall() {
        return Arrays.copyOf(data, size);
    }

    public void unmarshall(byte[] bytes, int offset, int length) {
        data = Arrays.copyOfRange(bytes, offset, offset + length);
        size = length;
        pos = 0;
    }

    private ByteBuffer room(int n) {
        if (pos + n > data.length) data = Arrays.copyOf(data, Math.max(data.length * 2, pos + n + 64));
        ByteBuffer b = ByteBuffer.wrap(data, pos, n).order(ByteOrder.LITTLE_ENDIAN);
        pos += n;
        size = Math.max(size, pos);
        return b;
    }

    private ByteBuffer have(int n) {
        if (pos + n > size) return null;
        ByteBuffer b = ByteBuffer.wrap(data, pos, n).order(ByteOrder.LITTLE_ENDIAN);
        pos += n;
        return b;
    }

    public void writeInt(int v) {
        room(4).putInt(v);
    }

    public void writeLong(long v) {
        room(8).putLong(v);
    }

    public void writeFloat(float v) {
        room(4).putFloat(v);
    }

    public void writeString(String s) {
        if (s == null) {
            writeInt(-1);
            return;
        }
        writeInt(s.length());
        int bytes = (s.length() + 1) * 2;
        int padded = (bytes + 3) & ~3;
        ByteBuffer b = room(padded);
        for (int i = 0; i < s.length(); i++) b.putChar(s.charAt(i));
        // the terminator and the padding stay zero
        for (int i = s.length() * 2; i < padded; i++) b.put((byte) 0);
    }

    public int readInt() {
        ByteBuffer b = have(4);
        return b == null ? 0 : b.getInt();
    }

    public long readLong() {
        ByteBuffer b = have(8);
        return b == null ? 0L : b.getLong();
    }

    public float readFloat() {
        ByteBuffer b = have(4);
        return b == null ? 0f : b.getFloat();
    }

    public String readString() {
        int n = readInt();
        if (n < 0) return null;
        int padded = ((n + 1) * 2 + 3) & ~3;
        ByteBuffer b = have(padded);
        if (b == null) return null;
        char[] c = new char[n];
        for (int i = 0; i < n; i++) c[i] = b.getChar();
        return new String(c);
    }
}
