package io.github.alexgorbatchev.updater;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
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
