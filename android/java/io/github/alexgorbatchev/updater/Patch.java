package io.github.alexgorbatchev.updater;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Turns the installed APK into the next one. A patch is a bsdiff stream compressed with zlib.
 * {@code tools/apk-patch} makes it and has to build the same base.
 */
final class Patch {
    /** What a patch applies to. */
    enum Base {
        /** The unpacked entries, which are the same however the APK stores them. */
        CONTENTS,
        /** The APK itself, followed by its compressed entries, unpacked. */
        APK
    }

    private static final int BUFFER = 64 << 10;

    private Patch() {}

    /**
     * Write at most {@code size} bytes to {@code target}. The caller has to check them, because a
     * patch for another APK gives a wrong result without an error. Returns false once the result is
     * no longer wanted.
     */
    static boolean apply(
            File installed,
            Base kind,
            File patch,
            File scratch,
            File target,
            long size,
            BooleanSupplier wanted)
            throws IOException {
        try {
            return unpack(installed, kind, scratch, wanted)
                    && apply(scratch, patch, target, size, wanted);
        } finally {
            scratch.delete();
        }
    }

    private static boolean unpack(File apk, Base kind, File base, BooleanSupplier wanted)
            throws IOException {
        try (ZipFile zip = new ZipFile(apk);
                OutputStream out = new FileOutputStream(base)) {
            if (kind == Base.APK) {
                try (InputStream in = new FileInputStream(apk)) {
                    if (!copy(in, out, wanted)) return false;
                }
            }
            List<ZipEntry> entries = new ArrayList<>(Collections.list(zip.entries()));
            Collections.sort(entries, Comparator.comparing(ZipEntry::getName));
            for (ZipEntry entry : entries) {
                if (!belongs(entry, kind)) continue;
                try (InputStream in = zip.getInputStream(entry)) {
                    if (!copy(in, out, wanted)) return false;
                }
            }
        }
        return true;
    }

    private static boolean belongs(ZipEntry entry, Base kind) {
        if (kind == Base.APK) return entry.getMethod() != ZipEntry.STORED;
        // These two differ between an APK and its uncompressed copy.
        String name = entry.getName();
        return !name.equals("AndroidManifest.xml") && !name.startsWith("META-INF/");
    }

    private static boolean copy(InputStream in, OutputStream out, BooleanSupplier wanted)
            throws IOException {
        byte[] buffer = new byte[BUFFER];
        for (int n; (n = in.read(buffer)) >= 0; ) {
            if (!wanted.getAsBoolean()) return false;
            out.write(buffer, 0, n);
        }
        return true;
    }

    private static boolean apply(
            File base, File patch, File target, long size, BooleanSupplier wanted)
            throws IOException {
        byte[] fresh = new byte[BUFFER];
        byte[] old = new byte[BUFFER];
        byte[] control = new byte[24];
        try (RandomAccessFile from = new RandomAccessFile(base, "r");
                DataInputStream in =
                        new DataInputStream(
                                new BufferedInputStream(
                                        new InflaterInputStream(new FileInputStream(patch)),
                                        BUFFER));
                OutputStream out = new BufferedOutputStream(new FileOutputStream(target), BUFFER)) {
            long at = 0;
            long left = size;
            while (left > 0) {
                // Add so many bytes to the base, insert so many, then move within the base.
                in.readFully(control);
                ByteBuffer numbers = ByteBuffer.wrap(control).order(ByteOrder.LITTLE_ENDIAN);
                long add = numbers.getLong();
                long insert = numbers.getLong();
                long move = numbers.getLong();
                if (add < 0 || insert < 0 || add > left || insert > left - add) {
                    throw new IOException("The patch does not fit the package");
                }
                left -= add + insert;
                from.seek(at);
                for (long rest = add; rest > 0; ) {
                    if (!wanted.getAsBoolean()) return false;
                    int n = (int) Math.min(rest, BUFFER);
                    in.readFully(fresh, 0, n);
                    from.readFully(old, 0, n);
                    for (int i = 0; i < n; i++) fresh[i] += old[i];
                    out.write(fresh, 0, n);
                    rest -= n;
                }
                for (long rest = insert; rest > 0; ) {
                    if (!wanted.getAsBoolean()) return false;
                    int n = (int) Math.min(rest, BUFFER);
                    in.readFully(fresh, 0, n);
                    out.write(fresh, 0, n);
                    rest -= n;
                }
                // The highest bit is the sign, and the others are the distance.
                at += add + (move < 0 ? -(move & Long.MAX_VALUE) : move);
            }
        }
        return true;
    }
}
