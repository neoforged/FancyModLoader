/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fml.jarcontents;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * An index of the file entries of a ZIP file, sorted by name, for listing the files under a folder
 * without visiting every entry.
 * <p>The ZIP file is memory-mapped, and the index itself only holds the offsets of the central directory
 * records of all files, so names are read from the mapping when needed.
 */
final class CentralDirectoryIndex implements AutoCloseable {
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final int END_SIGNATURE = 0x06054b50;
    private static final int END_HEADER_SIZE = 22;
    private static final int ZIP64_LOCATOR_SIGNATURE = 0x07064b50;
    private static final int ZIP64_LOCATOR_SIZE = 20;
    private static final int ZIP64_END_SIGNATURE = 0x06064b50;
    private static final int CEN_SIGNATURE = 0x02014b50;
    private static final int CEN_HEADER_SIZE = 46;
    private static final int MAX_COMMENT_LENGTH = 0xFFFF;

    private final Arena arena;
    private final MemorySegment zip;
    /**
     * Absolute offsets of the central directory records of all files, sorted by file name.
     */
    private final int[] sortedRecords;

    private CentralDirectoryIndex(Arena arena, MemorySegment zip, int[] sortedRecords) {
        this.arena = arena;
        this.zip = zip;
        this.sortedRecords = sortedRecords;
    }

    /**
     * Returns null if the index would not list exactly the same files as {@link java.util.zip.ZipFile#entries()},
     * with names that are already normalized: when the central directory is not in the expected format, or it contains
     * duplicate names or names that {@link PathNormalization} would change or reject.
     */
    static @Nullable CentralDirectoryIndex build(Path path) throws IOException {
        var arena = Arena.ofShared();
        try {
            MemorySegment zip;
            try (var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                zip = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
            } catch (UnsupportedOperationException e) {
                // The path's file system provider cannot open or map file channels.
                arena.close();
                return null;
            }
            var records = readSortedRecords(zip);
            if (records != null) {
                return new CentralDirectoryIndex(arena, zip, records);
            }
        } catch (IOException | RuntimeException e) {
            arena.close();
            throw e;
        }
        arena.close();
        return null;
    }

    private static int @Nullable [] readSortedRecords(MemorySegment zip) {
        long endPos = findEndRecord(zip);
        if (endPos < 0) {
            return null;
        }
        long cenSize = Integer.toUnsignedLong(zip.get(INT_LE, endPos + 12));
        long cenEndPos = endPos;
        int entryCountHint = Short.toUnsignedInt(zip.get(SHORT_LE, endPos + 10));

        long locatorPos = endPos - ZIP64_LOCATOR_SIZE;
        if (locatorPos >= 0 && zip.get(INT_LE, locatorPos) == ZIP64_LOCATOR_SIGNATURE) {
            long zip64EndPos = zip.get(LONG_LE, locatorPos + 8);
            if (zip64EndPos < 0 || zip64EndPos + 56 > locatorPos || zip.get(INT_LE, zip64EndPos) != ZIP64_END_SIGNATURE) {
                return null;
            }
            long zip64CenSize = zip.get(LONG_LE, zip64EndPos + 40);
            // ZipFile ignores a ZIP64 record that contradicts the regular one; rather than replicate its rules, don't index.
            if (cenSize != 0xFFFFFFFFL && cenSize != zip64CenSize) {
                return null;
            }
            cenSize = zip64CenSize;
            cenEndPos = zip64EndPos;
            entryCountHint = (int) Math.min(zip.get(LONG_LE, zip64EndPos + 32), 1 << 20);
        }

        // Like ZipFile, locate the central directory relative to its end rather than by its recorded offset,
        // which tolerates data prepended to the archive.
        long cenPos = cenEndPos - cenSize;
        if (cenSize < 0 || cenPos < 0 || cenEndPos > Integer.MAX_VALUE) {
            return null;
        }

        var records = new int[Math.max(entryCountHint, 16)];
        int count = 0;
        var name = new byte[256];
        long pos = cenPos;
        while (pos < cenEndPos) {
            if (pos + CEN_HEADER_SIZE > cenEndPos || zip.get(INT_LE, pos) != CEN_SIGNATURE) {
                return null;
            }
            int nameLength = Short.toUnsignedInt(zip.get(SHORT_LE, pos + 28));
            int extraLength = Short.toUnsignedInt(zip.get(SHORT_LE, pos + 30));
            int commentLength = Short.toUnsignedInt(zip.get(SHORT_LE, pos + 32));
            long next = pos + CEN_HEADER_SIZE + nameLength + extraLength + commentLength;
            if (next > cenEndPos) {
                return null;
            }
            if (nameLength > name.length) {
                name = new byte[nameLength];
            }
            MemorySegment.copy(zip, ValueLayout.JAVA_BYTE, pos + CEN_HEADER_SIZE, name, 0, nameLength);
            boolean directory = nameLength > 0 && name[nameLength - 1] == '/';
            if (!directory) {
                if (!isNormalizedName(name, nameLength)) {
                    return null;
                }
                if (count == records.length) {
                    records = Arrays.copyOf(records, count * 2);
                }
                records[count++] = (int) pos;
            }
            pos = next;
        }

        records = Arrays.copyOf(records, count);
        var sorter = new RecordSorter(zip);
        sorter.sort(records);
        for (int i = 1; i < count; i++) {
            if (sorter.compare(records[i - 1], records[i]) == 0) {
                return null;
            }
        }
        return records;
    }

    private static long findEndRecord(MemorySegment zip) {
        long size = zip.byteSize();
        long lowest = Math.max(0, size - END_HEADER_SIZE - MAX_COMMENT_LENGTH);
        for (long pos = size - END_HEADER_SIZE; pos >= lowest; pos--) {
            if (zip.get(INT_LE, pos) == END_SIGNATURE
                    && pos + END_HEADER_SIZE + Short.toUnsignedInt(zip.get(SHORT_LE, pos + 20)) == size) {
                return pos;
            }
        }
        return -1;
    }

    /**
     * Checks that the name contains no backslashes, leading or repeated separators, or {@code .}/{@code ..} segments.
     */
    private static boolean isNormalizedName(byte[] name, int length) {
        if (length == 0) {
            return false;
        }
        int segmentStart = 0;
        for (int i = 0; i <= length; i++) {
            byte b = i < length ? name[i] : (byte) '/';
            if (b == '\\') {
                return false;
            }
            if (b == '/') {
                int segmentLength = i - segmentStart;
                if (segmentLength == 0) {
                    return false;
                }
                if (name[segmentStart] == '.' && (segmentLength == 1 || (segmentLength == 2 && name[segmentStart + 1] == '.'))) {
                    return false;
                }
                segmentStart = i + 1;
            }
        }
        return true;
    }

    /**
     * Calls the consumer with the name of every file whose name starts with the given prefix, in archive order.
     */
    void forEachWithPrefix(String prefix, Consumer<String> consumer) {
        var prefixBytes = MemorySegment.ofArray(prefix.getBytes(StandardCharsets.UTF_8));
        long prefixLength = prefixBytes.byteSize();

        int low = 0;
        int high = sortedRecords.length;
        while (low < high) {
            int mid = (low + high) >>> 1;
            int record = sortedRecords[mid];
            long nameStart = record + CEN_HEADER_SIZE;
            long mismatch = MemorySegment.mismatch(zip, nameStart, nameStart + nameLength(record), prefixBytes, 0, prefixLength);
            if (mismatch != -1 && mismatch < prefixLength && (mismatch == nameLength(record) || compareByte(zip, nameStart + mismatch, prefixBytes, mismatch) < 0)) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }

        int end = low;
        while (end < sortedRecords.length && startsWith(sortedRecords[end], prefixBytes)) {
            end++;
        }
        if (end == low) {
            return;
        }

        var matches = Arrays.copyOfRange(sortedRecords, low, end);
        Arrays.sort(matches);
        for (int record : matches) {
            var name = zip.asSlice(record + CEN_HEADER_SIZE, nameLength(record)).toArray(ValueLayout.JAVA_BYTE);
            consumer.accept(new String(name, StandardCharsets.UTF_8));
        }
    }

    private boolean startsWith(int record, MemorySegment prefix) {
        long prefixLength = prefix.byteSize();
        if (nameLength(record) < prefixLength) {
            return false;
        }
        long nameStart = record + CEN_HEADER_SIZE;
        return MemorySegment.mismatch(zip, nameStart, nameStart + prefixLength, prefix, 0, prefixLength) == -1;
    }

    private int nameLength(int record) {
        return Short.toUnsignedInt(zip.get(SHORT_LE, record + 28));
    }

    private static int compareByte(MemorySegment a, long aPos, MemorySegment b, long bPos) {
        return Integer.compare(Byte.toUnsignedInt(a.get(ValueLayout.JAVA_BYTE, aPos)), Byte.toUnsignedInt(b.get(ValueLayout.JAVA_BYTE, bPos)));
    }

    @Override
    public void close() {
        arena.close();
    }

    /**
     * Merge sort of record offsets by name. Runs that are already in order are not merged,
     * so archives written in mostly sorted order are cheap to index.
     */
    private static final class RecordSorter {
        private static final int INSERTION_SORT_THRESHOLD = 16;

        private final MemorySegment zip;

        RecordSorter(MemorySegment zip) {
            this.zip = zip;
        }

        void sort(int[] records) {
            var scratch = records.clone();
            sort(scratch, records, 0, records.length);
        }

        /**
         * Sorts {@code dst[from, to)}, using {@code src[from, to)}, which holds the same elements, as scratch space.
         */
        private void sort(int[] src, int[] dst, int from, int to) {
            if (to - from <= INSERTION_SORT_THRESHOLD) {
                insertionSort(dst, from, to);
                return;
            }
            int mid = (from + to) >>> 1;
            sort(dst, src, from, mid);
            sort(dst, src, mid, to);
            if (compare(src[mid - 1], src[mid]) <= 0) {
                System.arraycopy(src, from, dst, from, to - from);
                return;
            }
            int i = from;
            int j = mid;
            for (int k = from; k < to; k++) {
                if (j >= to || (i < mid && compare(src[i], src[j]) <= 0)) {
                    dst[k] = src[i++];
                } else {
                    dst[k] = src[j++];
                }
            }
        }

        private void insertionSort(int[] a, int from, int to) {
            for (int i = from + 1; i < to; i++) {
                int value = a[i];
                int j = i - 1;
                while (j >= from && compare(a[j], value) > 0) {
                    a[j + 1] = a[j];
                    j--;
                }
                a[j + 1] = value;
            }
        }

        int compare(int recordA, int recordB) {
            long aStart = recordA + CEN_HEADER_SIZE;
            long bStart = recordB + CEN_HEADER_SIZE;
            int aLength = Short.toUnsignedInt(zip.get(SHORT_LE, recordA + 28));
            int bLength = Short.toUnsignedInt(zip.get(SHORT_LE, recordB + 28));
            long mismatch = MemorySegment.mismatch(zip, aStart, aStart + aLength, zip, bStart, bStart + bLength);
            if (mismatch == -1) {
                return 0;
            }
            if (mismatch == aLength) {
                return -1;
            }
            if (mismatch == bLength) {
                return 1;
            }
            return compareByte(zip, aStart + mismatch, zip, bStart + mismatch);
        }
    }
}
