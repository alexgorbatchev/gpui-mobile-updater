package io.github.alexgorbatchev.updater;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import io.github.alexgorbatchev.updater.State.Kind;
import io.github.alexgorbatchev.updater.State.Reason;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class EngineTest {
    private static final byte[] APK = new byte[1 << 20];
    private static final long WEEK = TimeUnit.DAYS.toMillis(7);

    static {
        for (int i = 0; i < APK.length; i++) APK[i] = (byte) (i * 31);
    }

    @TempDir Path directory;
    private HttpServer server;
    private ExecutorService workers;
    private final Map<String, byte[]> files = new ConcurrentHashMap<>();
    private final BlockingQueue<State> states = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> calls = new LinkedBlockingQueue<>();
    private final Phone phone = new Phone();

    /** When set, the server sends half a package and then waits. */
    private volatile CountDownLatch stall;

    private final AtomicInteger requests = new AtomicInteger();
    private Engine engine;

    private final class Phone implements Engine.Device {
        volatile boolean allowed = true;
        volatile long now;
        volatile Reason verdict;
        volatile Reason refusal;
        volatile File storage;
        volatile long checkedAt;
        volatile String manifest;

        /** The checksum of the release being downloaded. Outlives the app, like the download. */
        volatile String download;

        final AtomicInteger started = new AtomicInteger();

        @Override
        public long versionCode() {
            return 11;
        }

        @Override
        public int sdk() {
            return 34;
        }

        @Override
        public String[] abis() {
            return new String[] {"arm64-v8a", "armeabi-v7a"};
        }

        @Override
        public File directory() {
            return storage;
        }

        @Override
        public long now() {
            return now;
        }

        @Override
        public long checkedAt() {
            return checkedAt;
        }

        @Override
        public String manifest() {
            return manifest;
        }

        @Override
        public void remember(long at, String text) {
            checkedAt = at;
            manifest = text;
        }

        @Override
        public boolean canInstall() {
            return allowed;
        }

        @Override
        public void requestPermission() {
            calls.add("settings");
        }

        @Override
        public void fetch(Release release) throws UpdateException {
            if (refusal != null) throw new UpdateException(refusal, "No", null);
            if (!fetching(release)) started.incrementAndGet();
            download = release.sha256;
        }

        @Override
        public boolean fetching(Release release) {
            return release.sha256.equals(download);
        }

        @Override
        public boolean receive(Release release, File target, Engine.Progress progress)
                throws UpdateException {
            long done = 0;
            try (InputStream in = release.url.openStream();
                    OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[64 << 10];
                for (int n; (n = in.read(buffer)) >= 0; ) {
                    out.write(buffer, 0, n);
                    done += n;
                    if (download == null || !progress.at(done)) return false;
                }
            } catch (IOException error) {
                throw new UpdateException(Reason.NETWORK, "No", error);
            }
            return true;
        }

        @Override
        public void discard() {
            download = null;
        }

        @Override
        public void verify(File apk, Release release) throws UpdateException {
            if (verdict != null) throw new UpdateException(verdict, "No", null);
        }

        @Override
        public void install(File apk) {
            assertEquals(APK.length, apk.length());
            calls.add("install");
        }

        @Override
        public void abandon() {}

        @Override
        public void log(String message, Throwable error) {
            calls.add("log");
        }
    }

    @BeforeEach
    void serve() throws Exception {
        phone.storage = directory.toFile();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        workers = Executors.newCachedThreadPool();
        server.setExecutor(workers);
        server.createContext(
                "/",
                exchange -> {
                    requests.incrementAndGet();
                    byte[] body = files.get(exchange.getRequestURI().getPath());
                    if (body == null) {
                        exchange.sendResponseHeaders(404, -1);
                        exchange.close();
                        return;
                    }
                    exchange.sendResponseHeaders(200, 0);
                    CountDownLatch wait = body == APK ? stall : null;
                    try (OutputStream out = exchange.getResponseBody()) {
                        int half = wait == null ? body.length : body.length / 2;
                        out.write(body, 0, half);
                        out.flush();
                        if (wait != null) wait.await();
                        out.write(body, half, body.length - half);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                    }
                });
        server.start();
        files.put("/app.apk", APK);
        publish(manifest(12));
        engine = new Engine(phone, url("/update.json"), states::add);
    }

    @AfterEach
    void stop() {
        if (stall != null) stall.countDown();
        server.stop(0);
        workers.shutdownNow();
    }

    private URL url(String path) throws Exception {
        return new URL("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    private JSONObject manifest(int version) throws Exception {
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(APK));
        return new JSONObject()
                .put("schema", 1)
                .put("versionCode", version)
                .put("versionName", "1." + version)
                .put("notes", "Faster foxes")
                .put(
                        "apks",
                        new JSONObject()
                                .put(
                                        "arm64-v8a",
                                        new JSONObject()
                                                .put("url", url("/app.apk"))
                                                .put("size", APK.length)
                                                .put("sha256", digest)));
    }

    private static JSONObject apk(JSONObject manifest) {
        return manifest.getJSONObject("apks").getJSONObject("arm64-v8a");
    }

    private void publish(JSONObject manifest) {
        files.put("/update.json", manifest.toString().getBytes());
    }

    private State next() throws Exception {
        State state = states.poll(10, TimeUnit.SECONDS);
        assertNotNull(state, "No further state after " + engine.state().kind);
        return state;
    }

    /** Skip progress reports. */
    private State expect(Kind kind) throws Exception {
        State state = next();
        while (state.kind == Kind.DOWNLOADING && kind != Kind.DOWNLOADING) state = next();
        assertEquals(kind, state.kind);
        return state;
    }

    private void offer() throws Exception {
        engine.check();
        expect(Kind.CHECKING);
        State state = expect(Kind.AVAILABLE);
        assertEquals("1.12", state.release.versionName);
        assertEquals("Faster foxes", state.release.notes);
    }

    private Reason failure() throws Exception {
        engine.install();
        State state = next();
        while (state.kind == Kind.DOWNLOADING || state.kind == Kind.INSTALLING) state = next();
        assertEquals(Kind.FAILED, state.kind);
        assertEquals("1.12", state.release.versionName);
        assertEquals("log", calls.poll(10, TimeUnit.SECONDS));
        return state.reason;
    }

    private Release parse(JSONObject manifest) throws Exception {
        return Release.parse(manifest.toString(), 11, 34, phone.abis());
    }

    @Test
    void downloadsOnceAndReportsProgress() throws Exception {
        offer();
        engine.install();
        long done = -1;
        State state = next();
        while (state.kind == Kind.DOWNLOADING) {
            assertTrue(state.done > done);
            done = state.done;
            state = next();
        }
        assertEquals(APK.length, done);
        assertEquals(Kind.INSTALLING, state.kind);
        assertEquals("install", calls.poll(10, TimeUnit.SECONDS));
        assertNull(phone.download, "Only the verified copy is kept");

        engine.confirming();
        expect(Kind.CONFIRMING);
        engine.finished(Reason.NONE);
        expect(Kind.AVAILABLE);
        int before = requests.get();
        engine.install();
        expect(Kind.INSTALLING);
        assertEquals("install", calls.poll(10, TimeUnit.SECONDS));
        assertEquals(before, requests.get(), "The verified package is downloaded only once");
        engine.finished(Reason.BLOCKED);
        assertEquals(Reason.BLOCKED, expect(Kind.FAILED).reason);
        engine.cancel();
        expect(Kind.AVAILABLE);
    }

    @Test
    void aRequestedCheckAlwaysAnswers() throws Exception {
        files.remove("/update.json");
        for (String answer : new String[] {null, "<html>", " ".repeat(300 << 10)}) {
            if (answer != null) files.put("/update.json", answer.getBytes());
            engine.check();
            assertNull(expect(Kind.CHECKING).release);
            assertNull(expect(Kind.UNREACHABLE).release);
            assertEquals("log", calls.poll(10, TimeUnit.SECONDS));
        }
        publish(manifest(11));
        engine.check();
        expect(Kind.CHECKING);
        assertNull(expect(Kind.CURRENT).release);
        engine.install();
        engine.cancel();
        assertEquals(Kind.CURRENT, engine.state().kind);
        assertTrue(states.isEmpty());
    }

    @Test
    void anOfferOutlastsAFailedCheckButNotAWithdrawnRelease() throws Exception {
        offer();
        files.remove("/update.json");
        engine.check();
        assertEquals("1.12", expect(Kind.AVAILABLE).release.versionName);
        publish(manifest(11));
        engine.check();
        expect(Kind.CURRENT);
        assertTrue(states.isEmpty());
    }

    @Test
    void askingDuringAScheduledCheckReportsItsResult() throws Exception {
        phone.now = 10 * WEEK;
        publish(manifest(11));
        synchronized (engine) {
            engine.checkEvery(WEEK);
            engine.check();
            engine.check();
        }
        expect(Kind.CHECKING);
        expect(Kind.CURRENT);
        assertEquals(1, requests.get());
        assertTrue(states.isEmpty());
    }

    /** Runs the app again after its process ended. */
    private void restart() throws Exception {
        states.clear();
        engine = new Engine(phone, url("/update.json"), states::add);
        engine.restore();
    }

    /** Asserts that nothing reaches the server. */
    private void quiet(Runnable action) throws Exception {
        int before = requests.get();
        action.run();
        Thread.sleep(100);
        assertEquals(before, requests.get());
    }

    private void await(int count) throws Exception {
        for (int i = 0; requests.get() < count && i < 1000; i++) Thread.sleep(5);
        assertEquals(count, requests.get());
    }

    @Test
    void checksNothingUnlessAsked() throws Exception {
        phone.now = 10 * WEEK;
        quiet(
                () -> {
                    engine.restore();
                    engine.resumed();
                    engine.checkEvery(0);
                    engine.resumed();
                });
        assertThrows(IllegalArgumentException.class, () -> engine.checkEvery(-1));
        assertTrue(states.isEmpty());
    }

    @Test
    void aScheduleLimitsChecksAcrossRestarts() throws Exception {
        phone.now = 10 * WEEK;
        engine.checkEvery(WEEK);
        expect(Kind.AVAILABLE);
        phone.now += WEEK - 1;
        quiet(engine::resumed);
        restart();
        quiet(() -> engine.checkEvery(WEEK));
        assertEquals("1.12", expect(Kind.AVAILABLE).release.versionName);

        phone.now += 1;
        publish(manifest(11));
        engine.resumed();
        assertNull(expect(Kind.IDLE).release);

        phone.now += 3 * WEEK;
        publish(manifest(12));
        restart();
        engine.checkEvery(WEEK);
        expect(Kind.AVAILABLE);
        // The clock was ahead during the last check.
        phone.now -= 2 * WEEK;
        int before = requests.get();
        engine.resumed();
        await(before + 1);
    }

    @Test
    void onlyAnAnswerUsesUpAScheduledCheck() throws Exception {
        phone.now = 10 * WEEK;
        URL reachable = url("/update.json");
        engine = new Engine(phone, new URL("http://127.0.0.1:1/update.json"), states::add);
        engine.checkEvery(WEEK);
        assertEquals("log", calls.poll(10, TimeUnit.SECONDS));
        assertEquals(0, phone.checkedAt);

        for (String answer : new String[] {"missing", "<html>", "address"}) {
            phone.checkedAt = 0;
            files.remove("/update.json");
            if (answer.equals("<html>")) files.put("/update.json", answer.getBytes());
            if (answer.equals("address")) {
                JSONObject manifest = manifest(12);
                apk(manifest).put("url", "nowhere");
                publish(manifest);
            }
            engine = new Engine(phone, reachable, states::add);
            engine.checkEvery(WEEK);
            assertEquals("log", calls.poll(10, TimeUnit.SECONDS));
            assertEquals(phone.now, phone.checkedAt, answer);
        }
        assertTrue(states.isEmpty());
    }

    @Test
    void anUnreadableMemoryIsIgnored() throws Exception {
        phone.manifest = "{";
        engine.restore();
        assertEquals("log", calls.poll());
        assertEquals(Kind.IDLE, engine.state().kind);
    }

    @Test
    void removesPackagesThatAreNoLongerOffered() throws Exception {
        Path old = Files.write(directory.resolve("10-old"), new byte[] {1});
        offer();
        assertFalse(Files.exists(old));
        Path installed = Files.write(directory.resolve("11-installed"), new byte[] {1});
        phone.manifest = manifest(11).toString();
        restart();
        assertFalse(Files.exists(installed));
        assertTrue(states.isEmpty());
    }

    @Test
    void waitsForPermissionAndContinuesOnReturn() throws Exception {
        phone.allowed = false;
        offer();
        engine.install();
        expect(Kind.PERMISSION);
        engine.resumed();
        assertTrue(calls.isEmpty());
        engine.install();
        assertEquals("settings", calls.poll());
        engine.cancel();
        expect(Kind.AVAILABLE);
        engine.install();
        expect(Kind.PERMISSION);
        phone.allowed = true;
        engine.resumed();
        expect(Kind.INSTALLING);
        assertEquals("install", calls.poll(10, TimeUnit.SECONDS));
    }

    @Test
    void anAbandonedDownloadCannotInstall() throws Exception {
        offer();
        stall = new CountDownLatch(1);
        engine.install();
        expect(Kind.DOWNLOADING);
        while (next().done < APK.length / 4) {}
        engine.install();
        engine.check();
        engine.cancel();
        assertNull(phone.download);
        expect(Kind.AVAILABLE);
        stall.countDown();
        stall = null;
        while (directory.toFile().list().length > 0) Thread.sleep(5);
        assertTrue(calls.isEmpty());
        assertTrue(states.isEmpty());
        engine.finished(Reason.SYSTEM);
        engine.confirming();
        assertEquals(Kind.AVAILABLE, engine.state().kind);
    }

    @Test
    void continuesADownloadThatOutlivedTheApp() throws Exception {
        offer();
        phone.download = engine.state().release.sha256;
        restart();
        expect(Kind.AVAILABLE);
        expect(Kind.INSTALLING);
        assertEquals("install", calls.poll(10, TimeUnit.SECONDS));
        assertEquals(0, phone.started.get(), "It does not start over");
    }

    @Test
    void dropsADownloadItCannotContinue() throws Exception {
        offer();
        String current = engine.state().release.sha256;
        phone.allowed = false;
        phone.download = current;
        restart();
        expect(Kind.AVAILABLE);
        assertNull(phone.download);

        phone.allowed = true;
        phone.manifest = manifest(11).toString();
        phone.download = current;
        restart();
        assertNull(phone.download);
        assertTrue(states.isEmpty());
        assertTrue(calls.isEmpty());
    }

    @Test
    void aDownloadRemovedThroughAndroidIsOfferedAgain() throws Exception {
        offer();
        stall = new CountDownLatch(1);
        engine.install();
        while (next().done < APK.length / 4) {}
        phone.download = null;
        stall.countDown();
        expect(Kind.AVAILABLE);
        assertTrue(calls.isEmpty());
    }

    @Test
    void namesTheCauseOfAFailure() throws Exception {
        offer();
        files.remove("/app.apk");
        assertEquals(Reason.NETWORK, failure());
        files.put("/app.apk", new byte[APK.length - 1]);
        assertEquals(Reason.DAMAGED, failure());
        files.put("/app.apk", new byte[APK.length + 1]);
        assertEquals(Reason.DAMAGED, failure());
        files.put("/app.apk", new byte[APK.length]);
        assertEquals(Reason.DAMAGED, failure());
        files.put("/app.apk", APK);
        phone.verdict = Reason.REJECTED;
        assertEquals(Reason.REJECTED, failure());
        phone.verdict = null;
        phone.refusal = Reason.SYSTEM;
        phone.storage = Files.createDirectory(directory.resolve("empty")).toFile();
        assertEquals(Reason.SYSTEM, failure());
        assertNull(phone.download, "A failed download is not continued");
        phone.refusal = null;
        engine.install();
        expect(Kind.INSTALLING);
    }

    @Test
    void ignoresReleasesThisDeviceCannotUse() throws Exception {
        assertNotNull(parse(manifest(12)));
        assertNull(parse(manifest(11)));
        assertNull(parse(manifest(12).put("schema", 2)));
        assertNull(parse(manifest(12).put("minSdk", 35)));
        assertNotNull(parse(manifest(12).put("minSdk", 34)));
        JSONObject encrypted = manifest(12);
        apk(encrypted).put("encryption", "aes-256-gcm");
        assertNull(parse(encrypted));

        JSONObject other = manifest(12);
        JSONObject apks = other.getJSONObject("apks");
        apks.put("x86_64", apks.remove("arm64-v8a"));
        assertNull(parse(other));
        apks.put("universal", apks.remove("x86_64"));
        assertNotNull(parse(other));
    }

    @Test
    void refusesMalformedPackages() throws Exception {
        for (Map.Entry<String, Object> change :
                List.<Map.Entry<String, Object>>of(
                        Map.entry("size", 0),
                        Map.entry("size", Release.MAX_BYTES + 1),
                        Map.entry("sha256", "../../score"),
                        Map.entry("url", "http://example.com/app.apk"),
                        Map.entry("url", "file:///sdcard/app.apk"))) {
            JSONObject manifest = manifest(12);
            apk(manifest).put(change.getKey(), change.getValue());
            assertThrows(JSONException.class, () -> parse(manifest), change.toString());
        }
        assertTrue(Http.allowed(new URL("https://example.com/app.apk")));
        assertThrows(IOException.class, () -> Http.text(new URL("ftp://127.0.0.1/a")));
    }
}
