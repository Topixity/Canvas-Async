package io.canvasmc.canvas.chunk;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * A compact form of the 16x16x16 values of a chunk section (palette indices or light levels) which can still be read at random positions.
 * <p>
 * The section is split into 64 cubes of 4x4x4 values. The packed data starts with 64 shorts, one per cube: the upper 4 bits are the kind, the lower 12 bits the
 * value of a uniform cube or the offset of its data. Cubes with up to two and up to four different values store those followed by 1 or 2 bits per position, the
 * others 4 or 8 bits per position. Equal cubes share their data. Packed data never changes.
 * <p>
 * Positions are {@code y << 8 | z << 4 | x} everywhere.
 */
public final class SectionPacker {
    private static final VarHandle LONGS = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle SHORTS = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);

    private static final int CUBES = 64;
    private static final int HEADER = CUBES * 2;
    private static final int UNIFORM = 0;
    private static final int TWO_VALUES = 1; // 2 bytes + 64 * 1 bit
    private static final int FOUR_VALUES = 2; // 4 bytes + 64 * 2 bits
    private static final int NIBBLES = 3; // 64 * 4 bits
    private static final int BYTES = 4; // 64 * 8 bits

    /** The most bits per value that can be packed */
    public static final int MAX_BITS = 8;

    private static final VarHandle INTS = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long EACH_NIBBLE = 0x1111111111111111L;
    private static final long HASH = 0x9E3779B97F4A7C15L;
    private static final int ROWS_LIMIT = 2048 * 3 / 4;

    private final long[] rows = new long[256];
    private final byte[] values = new byte[4096];
    private final byte[] cube = new byte[CUBES];
    private final byte[] buffer = new byte[HEADER + 4096];
    private final int[] indexOf = new int[256];
    private final byte[] distinct = new byte[5];
    private final int[] table = new int[128]; // header entries of cubes with data, by hash
    long packed; // number of arrays packed, for the log of the self check

    public static int get(final byte[] packed, final int position) {
        final int header = (short)SHORTS.get(packed, (position >>> 6 & 0x30 | position >>> 4 & 0xC | position >>> 2 & 3) << 1);
        final int offset = header & 0xFFF;
        final int cell = position >>> 4 & 0x30 | position >>> 2 & 0xC | position & 3;
        return switch (header >>> 12) {
            case UNIFORM -> offset;
            case TWO_VALUES -> packed[offset + (packed[offset + 2 + (cell >>> 3)] >>> (cell & 7) & 1)] & 0xFF;
            case FOUR_VALUES -> packed[offset + (packed[offset + 4 + (cell >>> 2)] >>> ((cell & 3) << 1) & 3)] & 0xFF;
            case NIBBLES -> packed[offset + (cell >>> 1)] >>> ((cell & 1) << 2) & 0xF;
            default -> packed[offset + cell] & 0xFF;
        };
    }

    /**
     * Packs data in the format of {@link net.minecraft.util.SimpleBitStorage} with 4096 values.
     *
     * @return null if it is not supported or would not save at least a quarter
     */
    public byte @Nullable [] pack(final long[] data, final int bits) {
        if (bits == 4) {
            return this.packRows(data);
        }
        if (bits > MAX_BITS) {
            return null;
        }
        final byte[] values = this.values;
        final int perLong = 64 / bits;
        final int mask = (1 << bits) - 1;
        for (int i = 0, position = 0; position < 4096; ++i) {
            long word = data[i];
            for (int end = Math.min(4096, position + perLong); position < end; ++position) {
                values[position] = (byte)((int)word & mask);
                word >>>= bits;
            }
            if (word != 0L) {
                return null; // unused bits are set, they would get lost
            }
        }
        return this.pack((data.length * 8) * 3 / 4);
    }

    /**
     * Packs 2048 bytes with 4 bits per value.
     *
     * @return null if it would not save at least a quarter
     */
    public byte @Nullable [] packNibbles(final byte[] data) {
        final long[] rows = this.rows;
        for (int i = 0; i < 256; ++i) {
            rows[i] = (long)LONGS.get(data, i << 3);
        }
        return this.packRows(rows);
    }

    /** The same as below for 4 bits per value, which is by far the most frequent size: every row of 16 values is one word */
    private byte @Nullable [] packRows(final long[] rows) {
        final byte[] out = this.buffer;
        final int[] indexOf = this.indexOf;
        Arrays.fill(this.table, 0);
        int size = HEADER;

        for (int index = 0; index < CUBES; ++index) {
            // 4 layers of the cube, 16 values each
            final int origin = (index & 0x30) << 2 | index & 0xC; // y << 4 | z
            final int shift = (index & 3) << 4;
            final long layer0 = getLayer(rows, origin, shift);
            final long layer1 = getLayer(rows, origin + 16, shift);
            final long layer2 = getLayer(rows, origin + 32, shift);
            final long layer3 = getLayer(rows, origin + 48, shift);

            final int first = (int)layer0 & 0xF;
            final long uniform = first * EACH_NIBBLE;
            if (layer0 == uniform && layer1 == uniform && layer2 == uniform && layer3 == uniform) {
                SHORTS.set(out, index << 1, (short)(UNIFORM << 12 | first));
                continue;
            }
            final int present = getPresent(layer0) | getPresent(layer1) | getPresent(layer2) | getPresent(layer3); // bit n: there is a value n
            final int count = Integer.bitCount(present);
            final int start = size;
            final int kind;
            if (count == 2) {
                kind = TWO_VALUES;
                final int low = Integer.numberOfTrailingZeros(present);
                out[size] = (byte)low;
                out[size + 1] = (byte)(31 - Integer.numberOfLeadingZeros(present));
                size += 2;
                final long all = low * EACH_NIBBLE;
                SHORTS.set(out, size, getDifferent(layer0, all));
                SHORTS.set(out, size + 2, getDifferent(layer1, all));
                SHORTS.set(out, size + 4, getDifferent(layer2, all));
                SHORTS.set(out, size + 6, getDifferent(layer3, all));
                size += 8;
            } else if (count <= 4) {
                kind = FOUR_VALUES;
                out[size + 3] = 0;
                for (int i = 0, rest = present; rest != 0; ++i, rest &= rest - 1) {
                    final int value = Integer.numberOfTrailingZeros(rest);
                    out[size + i] = (byte)value;
                    indexOf[value] = i;
                }
                size += 4;
                INTS.set(out, size, getIndices(layer0, indexOf));
                INTS.set(out, size + 4, getIndices(layer1, indexOf));
                INTS.set(out, size + 8, getIndices(layer2, indexOf));
                INTS.set(out, size + 12, getIndices(layer3, indexOf));
                size += 16;
            } else {
                kind = NIBBLES;
                LONGS.set(out, size, layer0);
                LONGS.set(out, size + 8, layer1);
                LONGS.set(out, size + 16, layer2);
                LONGS.set(out, size + 24, layer3);
                size += 32;
            }

            // use the data of an equal cube if there is one
            final long hash = (((layer0 * HASH + layer1) * HASH + layer2) * HASH + layer3) * HASH;
            final int length = size - start;
            int slot = (int)(hash >>> 57);
            int offset = start;
            for (int other; (other = this.table[slot]) != 0; slot = slot + 1 & 127) {
                final int otherOffset = other & 0xFFF;
                if (other >>> 12 == kind && Arrays.equals(out, start, size, out, otherOffset, otherOffset + length)) {
                    offset = otherOffset;
                    size = start;
                    break;
                }
            }
            if (size > ROWS_LIMIT) {
                this.clearRowIndex();
                return null;
            }
            final int header = kind << 12 | offset;
            this.table[slot] = header;
            SHORTS.set(out, index << 1, (short)header);
        }
        this.clearRowIndex();
        ++this.packed;
        return Arrays.copyOf(out, size);
    }

    private void clearRowIndex() {
        Arrays.fill(this.indexOf, 0, 16, 0); // the general method expects zeros
    }

    private static long getLayer(final long[] rows, final int origin, final int shift) {
        return rows[origin] >>> shift & 0xFFFFL
            | (rows[origin + 1] >>> shift & 0xFFFFL) << 16
            | (rows[origin + 2] >>> shift & 0xFFFFL) << 32
            | rows[origin + 3] >>> shift << 48;
    }

    private static int getPresent(final long layer) {
        int ret = 0;
        for (int i = 0; i < 64; i += 4) {
            ret |= 1 << (int)(layer >>> i & 0xF);
        }
        return ret;
    }

    /** Bit n is set if value n is not the same in both */
    private static short getDifferent(final long layer, final long other) {
        final long diff = layer ^ other;
        return (short)Long.compress(diff | diff >>> 1 | diff >>> 2 | diff >>> 3, EACH_NIBBLE);
    }

    private static int getIndices(final long layer, final int[] indexOf) {
        int ret = 0;
        for (int i = 0; i < 16; ++i) {
            ret |= indexOf[(int)(layer >>> (i << 2)) & 0xF] << (i << 1);
        }
        return ret;
    }

    private byte @Nullable [] pack(final int limit) {
        final byte[] out = this.buffer;
        final byte[] cube = this.cube;
        final byte[] distinct = this.distinct;
        final int[] indexOf = this.indexOf; // index + 1 of the distinct values
        Arrays.fill(this.table, 0);
        int size = HEADER;

        for (int index = 0; index < CUBES; ++index) {
            final int origin = (index & 0x30) << 6 | (index & 0xC) << 4 | (index & 3) << 2;
            int count = 0;
            int max = 0;
            for (int cell = 0; cell < CUBES; ++cell) {
                final byte value = this.values[origin + ((cell & 0x30) << 4 | (cell & 0xC) << 2 | cell & 3)];
                cube[cell] = value;
                max = Math.max(max, value & 0xFF);
                if (count <= 4 && indexOf[value & 0xFF] == 0) {
                    distinct[count] = value;
                    indexOf[value & 0xFF] = ++count;
                }
            }

            final int start = size;
            int header;
            if (count == 1) {
                header = UNIFORM << 12 | distinct[0] & 0xFF;
            } else {
                if (size + CUBES + 4 > out.length) {
                    this.clearIndex(count);
                    return null;
                }
                if (count <= 4) {
                    final int shift = count == 2 ? 0 : 1; // log2 of the bits per value
                    final int values = 2 << shift;
                    final int length = 8 << shift;
                    header = (count == 2 ? TWO_VALUES : FOUR_VALUES) << 12;
                    for (int i = 0; i < values; ++i) {
                        out[size + i] = i < count ? distinct[i] : 0;
                    }
                    size += values;
                    Arrays.fill(out, size, size + length, (byte)0);
                    for (int cell = 0; cell < CUBES; ++cell) {
                        out[size + (cell << shift >>> 3)] |= (byte)(indexOf[cube[cell] & 0xFF] - 1 << (cell << shift & 7));
                    }
                    size += length;
                } else if (max < 16) {
                    header = NIBBLES << 12;
                    for (int cell = 0; cell < CUBES; cell += 2) {
                        out[size++] = (byte)(cube[cell] | cube[cell + 1] << 4);
                    }
                } else {
                    header = BYTES << 12;
                    System.arraycopy(cube, 0, out, size, CUBES);
                    size += CUBES;
                }

                // use the data of an equal cube if there is one
                int hash = 1;
                for (int i = start; i < size; ++i) {
                    hash = hash * 31 + out[i];
                }
                int slot = (hash ^ hash >>> 16) & 127;
                int offset = start;
                for (int other; (other = this.table[slot]) != 0; slot = slot + 1 & 127) {
                    final int otherOffset = other & 0xFFF;
                    if (other >>> 12 == header >>> 12 && Arrays.equals(out, start, size, out, otherOffset, otherOffset + size - start)) {
                        offset = otherOffset;
                        size = start;
                        break;
                    }
                }
                if (size > limit || offset > 0xFFF) {
                    this.clearIndex(count);
                    return null;
                }
                header |= offset;
                this.table[slot] = header;
            }
            SHORTS.set(out, index << 1, (short)header);
            this.clearIndex(count);
        }
        ++this.packed;
        return Arrays.copyOf(out, size);
    }

    private void clearIndex(final int count) {
        for (int i = 0; i < count; ++i) {
            this.indexOf[this.distinct[i] & 0xFF] = 0;
        }
    }

    /**
     * @return a new array in the format of {@link net.minecraft.util.SimpleBitStorage}
     */
    public static long[] unpack(final byte[] packed, final int bits) {
        if (bits == 4) {
            return unpackRows(packed);
        }
        final int perLong = 64 / bits;
        final long[] ret = new long[(4096 + perLong - 1) / perLong];
        for (int i = 0, position = 0; position < 4096; ++i) {
            long word = 0L;
            for (int shift = 0, end = Math.min(4096, position + perLong); position < end; ++position, shift += bits) {
                word |= (long)get(packed, position) << shift;
            }
            ret[i] = word;
        }
        return ret;
    }

    public static void unpackNibbles(final byte[] packed, final byte[] into) {
        final long[] rows = unpackRows(packed);
        for (int i = 0; i < 256; ++i) {
            LONGS.set(into, i << 3, rows[i]);
        }
    }

    /** 4 bits per value, so that every row of 16 values is one word */
    private static long[] unpackRows(final byte[] packed) {
        final long[] ret = new long[256];
        for (int index = 0; index < CUBES; ++index) {
            final int header = (short)SHORTS.get(packed, index << 1);
            final int offset = header & 0xFFF;
            final int origin = (index & 0x30) << 2 | index & 0xC; // y << 4 | z
            final int shift = (index & 3) << 4;
            for (int row = 0; row < 16; ++row) { // 4 values at a time
                final long four;
                switch (header >>> 12) {
                    case UNIFORM -> four = offset * 0x1111L;
                    case TWO_VALUES -> {
                        final int selected = packed[offset + 2 + (row >>> 1)] >>> ((row & 1) << 2) & 0xF;
                        final int second = (selected & 1 | (selected & 2) << 3 | (selected & 4) << 6 | (selected & 8) << 9) * 0xF;
                        four = packed[offset] * 0x1111 & ~second | packed[offset + 1] * 0x1111 & second;
                    }
                    case FOUR_VALUES -> {
                        final int selected = packed[offset + 4 + row];
                        four = packed[offset + (selected & 3)] | packed[offset + (selected >>> 2 & 3)] << 4
                            | packed[offset + (selected >>> 4 & 3)] << 8 | packed[offset + (selected >>> 6 & 3)] << 12;
                    }
                    case NIBBLES -> four = packed[offset + (row << 1)] & 0xFF | (packed[offset + (row << 1) + 1] & 0xFF) << 8;
                    default -> throw new IllegalStateException();
                }
                ret[origin + ((row & 0xC) << 2 | row & 3)] |= four << shift;
            }
        }
        return ret;
    }
}
