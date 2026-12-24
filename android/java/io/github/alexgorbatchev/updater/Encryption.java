package io.github.alexgorbatchev.updater;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Opens encrypted packages and patches. {@code tools/apk-patch} makes them.
 *
 * <p>A file starts with a header: the magic, 8 random bytes, the version code of the release and
 * the size of the content, both as big-endian integers. The content follows in records of 1 MiB,
 * each encrypted with AES-256-GCM and followed by its tag. The nonce of a record is the random
 * bytes and the number of the record, and the header is authenticated with each of them.
 */
final class Encryption {
    /** The name of this format in a manifest. */
    static final String FORMAT = "ANDAPK1";

    static final int KEY_BYTES = 32;

    private static final byte[] MAGIC = {'A', 'N', 'D', 'A', 'P', 'K', '1', '\n'};
    private static final int RANDOM = 8;
    private static final int HEADER = MAGIC.length + RANDOM + 8;
    private static final int RECORD = 1 << 20;
    private static final int TAG = 16;
    private static final int MAX_BYTES = 128 << 20;

    /** The file is intact but was encrypted with another key. */
    static final class WrongKey extends IOException {
        private static final long serialVersionUID = 1;

        WrongKey(Throwable cause) {
            super("The key does not open the file", cause);
        }
    }

    private Encryption() {}

    /**
     * Write the content of {@code file} to {@code target}, which is incomplete after an exception.
     * The caller has to check that the file arrived intact, because damage looks like a wrong key.
     * Returns false once the result is no longer wanted.
     */
    static boolean open(
            File file, byte[] key, long versionCode, File target, BooleanSupplier wanted)
            throws IOException {
        try (DataInputStream in = new DataInputStream(new FileInputStream(file));
                OutputStream out = new FileOutputStream(target)) {
            byte[] header = new byte[HEADER];
            in.readFully(header);
            ByteBuffer fields = ByteBuffer.wrap(header);
            byte[] magic = new byte[MAGIC.length];
            byte[] random = new byte[RANDOM];
            fields.get(magic).get(random);
            int version = fields.getInt();
            int left = fields.getInt();
            if (!Arrays.equals(magic, MAGIC)
                    || version != versionCode
                    || left <= 0
                    || left > MAX_BYTES) {
                throw new IOException("The file does not hold this release");
            }
            ByteBuffer nonce = ByteBuffer.allocate(RANDOM + 4).put(random);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            SecretKeySpec secret = new SecretKeySpec(key, "AES");
            byte[] record = new byte[RECORD + TAG];
            for (int number = 0; left > 0; number++) {
                if (!wanted.getAsBoolean()) return false;
                int size = Math.min(left, RECORD);
                in.readFully(record, 0, size + TAG);
                nonce.putInt(RANDOM, number);
                cipher.init(
                        Cipher.DECRYPT_MODE, secret, new GCMParameterSpec(8 * TAG, nonce.array()));
                cipher.updateAAD(header);
                out.write(cipher.doFinal(record, 0, size + TAG));
                left -= size;
            }
            if (in.read() >= 0) throw new IOException("The file goes on after its content");
            return true;
        } catch (GeneralSecurityException error) {
            throw new WrongKey(error);
        }
    }
}
