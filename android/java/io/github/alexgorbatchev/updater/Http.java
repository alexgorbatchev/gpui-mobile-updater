package io.github.alexgorbatchev.updater;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class Http {
    private static final int TIMEOUT_MS = 15_000;
    private static final int MAX_MANIFEST = 256 << 10;

    interface Progress {
        /** Returns false to abandon the download. */
        boolean at(long done);
    }

    /** The server was reached, but its answer is of no use. */
    static final class BadAnswer extends IOException {
        private static final long serialVersionUID = 1;

        BadAnswer(String message) {
            super(message);
        }
    }

    private Http() {}

    /** Plain HTTP is only good for a test server on the device itself. */
    static boolean allowed(URL url) {
        String host = url.getHost();
        return url.getProtocol().equals("https")
                || (url.getProtocol().equals("http")
                        && (host.equals("localhost") || host.equals("127.0.0.1")));
    }

    private static HttpURLConnection open(URL url) throws IOException {
        if (!allowed(url)) throw new IOException("Refusing " + url.getProtocol() + " address");
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setUseCaches(false);
        // Transparent compression would hide the real length.
        connection.setRequestProperty("Accept-Encoding", "identity");
        int status = connection.getResponseCode();
        if (status != HttpURLConnection.HTTP_OK) {
            connection.disconnect();
            throw new BadAnswer("HTTP " + status);
        }
        return connection;
    }

    static String text(URL url) throws IOException {
        HttpURLConnection connection = open(url);
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) >= 0; ) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_MANIFEST) throw new BadAnswer("Manifest is too large");
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            connection.disconnect();
        }
    }

    /** Returns false if {@code progress} abandoned the download. */
    static boolean download(Release release, File target, Progress progress)
            throws UpdateException {
        MessageDigest digest = sha256();
        long done = 0;
        HttpURLConnection connection = null;
        try {
            connection = open(release.url);
            try (InputStream in = connection.getInputStream();
                    FileOutputStream out = create(target)) {
                byte[] buffer = new byte[64 << 10];
                for (int n; (n = in.read(buffer)) >= 0; ) {
                    done += n;
                    if (done > release.size) break;
                    digest.update(buffer, 0, n);
                    write(out, buffer, n);
                    if (!progress.at(done)) return false;
                }
            }
        } catch (IOException error) {
            throw new UpdateException(State.Reason.NETWORK, "Download failed", error);
        } finally {
            if (connection != null) connection.disconnect();
        }
        // A connection can close early without an error.
        if (done < release.size) {
            throw new UpdateException(State.Reason.NETWORK, "Download ended early", null);
        }
        if (done > release.size || !hex(digest).equals(release.sha256)) {
            throw new UpdateException(State.Reason.DAMAGED, "Download does not match", null);
        }
        return true;
    }

    private static FileOutputStream create(File target) throws UpdateException {
        try {
            return new FileOutputStream(target);
        } catch (IOException error) {
            throw new UpdateException(State.Reason.STORAGE, "Cannot create the file", error);
        }
    }

    private static void write(FileOutputStream out, byte[] buffer, int n) throws UpdateException {
        try {
            out.write(buffer, 0, n);
        } catch (IOException error) {
            throw new UpdateException(State.Reason.STORAGE, "Cannot write the file", error);
        }
    }

    static boolean matches(File file, Release release) {
        if (file.length() != release.size) return false;
        MessageDigest digest = sha256();
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[64 << 10];
            for (int n; (n = in.read(buffer)) >= 0; ) digest.update(buffer, 0, n);
        } catch (IOException error) {
            return false;
        }
        return hex(digest).equals(release.sha256);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }

    private static String hex(MessageDigest digest) {
        StringBuilder text = new StringBuilder(64);
        for (byte b : digest.digest()) text.append(String.format("%02x", b));
        return text.toString();
    }
}
