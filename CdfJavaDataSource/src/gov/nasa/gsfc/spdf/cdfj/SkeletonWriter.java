package gov.nasa.gsfc.spdf.cdfj;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Vector;

/** Adapts cdfj's little-endian payloads to the skeleton's output encoding. */
final class SkeletonWriter extends GenericWriter {
    private final boolean network;

    SkeletonWriter(boolean row, String encoding) throws IOException {
        super(row);
        network = "NETWORK".equalsIgnoreCase(encoding);
        if (!network && !"IBMPC".equalsIgnoreCase(encoding)) {
            throw new IOException("Unsupported encoding: " + encoding);
        }
        cdr = new CDR() {
            @Override
            public ByteBuffer get() {
                ByteBuffer header = super.get();
                header.putInt(32, 8); // CDF release, scoped to this writer.
                return header;
            }
        };
        cdr.setEncoding(network ? 1 : 6);
    }

    /** Sets the standard explicit pad value in cdfj's internal byte order. */
    static void defaultPad(VDR v) {
        int type = v.dataType;
        ByteBuffer b = ByteBuffer.allocate(type >= 50 ? v.numElems : DataTypes.size[type]);
        b.order(ByteOrder.LITTLE_ENDIAN);
        switch (type) {
            case 1: case 41: b.put((byte) -127); break;
            case 2: b.putShort((short) -32767); break;
            case 4: b.putInt(-2147483647); break;
            case 8: case 33: b.putLong(Long.MIN_VALUE + 1); break;
            case 11: b.put((byte) 254); break;
            case 12: b.putShort((short) 65534); break;
            case 14: b.putInt(-2); break;
            case 21: case 44: b.putFloat(-1e30f); break;
            case 22: case 45: b.putDouble(-1e30); break;
            case 31: b.putDouble(0); break;
            case 32: b.putDouble(0).putDouble(0); break;
            case 51: case 52: b.put((byte) 32); break;
            default: return;
        }
        v.padValues = b.array();
        v.flags |= 2;
    }

    private static int width(int type) {
        return type == 32 ? 8 : DataTypes.size[type];
    }

    private static void reverse(byte[] bytes, int width) {
        for (int i = 0; i < bytes.length; i += width) {
            for (int j = 0; j < width / 2; j++) {
                byte tmp = bytes[i + j];
                bytes[i + j] = bytes[i + width - 1 - j];
                bytes[i + width - 1 - j] = tmp;
            }
        }
    }

    /** Writes the CDF, converting payloads before cdfj compresses them.
     * @param filename output filename
     * @param overwrite cdfj overwrite option
     * @return whether writing succeeded
     * @throws IOException if writing fails or precompressed data is supplied
     */
    @Override
    public synchronized boolean write(String filename, boolean overwrite) throws IOException {
        if (!network) {
            return super.write(filename, overwrite);
        }
        List<Runnable> restore = new ArrayList<>();
        try {
            for (Vector<AEDR> entries : attributeEntries.values()) {
                for (AEDR entry : entries) {
                    int w = width(entry.dataType);
                    if (w > 1) {
                        reverse(entry.values, w);
                        restore.add(() -> reverse(entry.values, w));
                    }
                }
            }
            for (DataContainer dc : dataContainers.values()) {
                int w = width(dc.vdr.dataType);
                if (w <= 1) continue;
                if (dc.doNotCompress) throw new IOException("Precompressed NETWORK data unsupported");
                if (dc.vdr.padValues != null) {
                    reverse(dc.vdr.padValues, w);
                    restore.add(() -> reverse(dc.vdr.padValues, w));
                }
                for (int i = 0; i < dc.bufs.size(); i++) {
                    ByteBuffer original = dc.bufs.get(i);
                    if (original == null) continue;
                    ByteBuffer copy = original.duplicate();
                    copy.position(0);
                    byte[] bytes = new byte[copy.remaining()];
                    copy.get(bytes);
                    reverse(bytes, w);
                    final int index = i;
                    dc.bufs.set(i, ByteBuffer.wrap(bytes));
                    restore.add(() -> dc.bufs.set(index, original));
                }
            }
            return super.write(filename, overwrite);
        } finally {
            for (int i = restore.size() - 1; i >= 0; i--) restore.get(i).run();
        }
    }
}
