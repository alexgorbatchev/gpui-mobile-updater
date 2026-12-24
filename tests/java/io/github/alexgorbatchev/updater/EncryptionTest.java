package io.github.alexgorbatchev.updater;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class EncryptionTest {
    // The Rust tests of the tool that encrypts read the same files.
    private static final Path FIXTURES = Path.of("tests/encryption");
    private static final int RECORD = 1 << 20;
    private static final int HEADER = 24;

    @TempDir Path directory;

    static byte[] key() throws IOException {
        return Files.readAllBytes(FIXTURES.resolve("update.key"));
    }

    static byte[] encrypt(byte[] key, int version, byte[] content) throws Exception {
        byte[] header =
                ByteBuffer.allocate(HEADER)
                        .put("ANDAPK1\nrandom_8".getBytes())
                        .putInt(version)
                        .putInt(content.length)
                        .array();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(header);
        for (int at = 0, number = 0; at < content.length; at += RECORD, number++) {
            byte[] nonce = ByteBuffer.allocate(12).put(header, 8, 8).putInt(number).array();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(128, nonce));
            cipher.updateAAD(header);
            out.write(cipher.doFinal(content, at, Math.min(RECORD, content.length - at)));
        }
        return out.toByteArray();
    }

    private byte[] open(byte[] file, byte[] key, long version) throws IOException {
        Path from = Files.write(directory.resolve("file"), file);
        Path to = directory.resolve("content");
        assertTrue(Encryption.open(from.toFile(), key, version, to.toFile(), () -> true));
        return Files.readAllBytes(to);
    }

    private static byte[] published() throws IOException {
        return Files.readAllBytes(FIXTURES.resolve("content.enc"));
    }

    @Test
    void publishedFilesStayReadable() throws Exception {
        byte[] content = new byte[RECORD + 1000];
        for (int i = 0; i < content.length; i++) content[i] = (byte) (i * 31);
        assertArrayEquals(content, open(published(), key(), 12));
        for (int size : new int[] {1, RECORD, 2 * RECORD}) {
            byte[] some = Arrays.copyOf(content, size);
            assertArrayEquals(some, open(encrypt(key(), 12, some), key(), 12));
        }
    }

    @Test
    void tellsAWrongKeyFromAnotherRelease() throws Exception {
        assertThrows(Encryption.WrongKey.class, () -> open(published(), new byte[32], 12));
        IOException other = assertThrows(IOException.class, () -> open(published(), key(), 13));
        assertFalse(other instanceof Encryption.WrongKey);
        long same = 12 + (1L << 32);
        assertThrows(IOException.class, () -> open(published(), key(), same));
    }

    @Test
    void refusesAChangeAnywhere() throws Exception {
        byte[] file = published();
        int[] places = {0, 8, 16, 20, 23, HEADER, HEADER + RECORD, file.length - 1};
        for (int place : places) {
            byte[] changed = file.clone();
            changed[place] ^= 1;
            assertThrows(IOException.class, () -> open(changed, key(), 12), "Byte " + place);
        }
        for (int size : new int[] {0, HEADER, HEADER + RECORD + 16, file.length - 1}) {
            byte[] cut = Arrays.copyOf(file, size);
            assertThrows(IOException.class, () -> open(cut, key(), 12), "Cut to " + size);
        }
        byte[] longer = Arrays.copyOf(file, file.length + 1);
        assertThrows(IOException.class, () -> open(longer, key(), 12));

        // The second record in place of the first.
        byte[] swapped = encrypt(key(), 12, new byte[2 * RECORD]);
        int record = RECORD + 16;
        byte[] first = Arrays.copyOfRange(swapped, HEADER, HEADER + record);
        System.arraycopy(swapped, HEADER + record, swapped, HEADER, record);
        System.arraycopy(first, 0, swapped, HEADER + record, record);
        assertThrows(IOException.class, () -> open(swapped, key(), 12));
    }

    @Test
    void refusesUnusableSizes() throws Exception {
        for (int size : new int[] {0, -1, (128 << 20) + 1}) {
            byte[] file = published();
            ByteBuffer.wrap(file).putInt(20, size);
            IOException error = assertThrows(IOException.class, () -> open(file, key(), 12));
            assertFalse(error instanceof Encryption.WrongKey, "Size " + size);
        }
    }

    @Test
    void stopsWhenItIsNotWanted() throws Exception {
        int[] left = {1};
        Path target = directory.resolve("content");
        assertFalse(
                Encryption.open(
                        FIXTURES.resolve("content.enc").toFile(),
                        key(),
                        12,
                        target.toFile(),
                        () -> left[0]-- > 0));
        assertEquals(RECORD, Files.size(target));
    }
}
