package io.github.alexgorbatchev.updater;

import io.github.alexgorbatchev.updater.State.Kind;
import io.github.alexgorbatchev.updater.State.Reason;

import org.json.JSONException;

import java.io.File;
import java.io.IOException;
import java.net.URL;

/** The update flow, without Android. Safe to call from any thread. */
final class Engine {
    interface Listener {
        /** Called in order, on whichever thread caused the change. Must not block. */
        void changed(State state);
    }

    interface Progress {
        /** Returns false to abandon the download. */
        boolean at(long done);
    }

    interface Device {
        long versionCode();

        int sdk();

        /** Supported ABIs, best first. */
        String[] abis();

        /** Private, disposable storage used by nothing else. */
        File directory();

        /** Wall-clock milliseconds, comparable after a restart. */
        long now();

        /** When the last check got an answer, or 0. */
        long checkedAt();

        /** The manifest from the last successful check, or null. */
        String manifest();

        /** Keep both for later runs of the app. */
        void remember(long checkedAt, String manifest);

        boolean canInstall();

        /** Open the settings screen that allows installs from this app. */
        void requestPermission();

        /** Start downloading, or continue with a download of the same release. Must not block. */
        void fetch(Release release) throws UpdateException;

        /** Whether this release is being downloaded, or was when the app last ran. */
        boolean fetching(Release release);

        /**
         * Wait for the download and copy it to {@code target}. It goes on without the app, so this
         * may find it further along than it was. Returns false if it was abandoned.
         */
        boolean receive(Release release, File target, Progress progress) throws UpdateException;

        /** Stop any download and delete what arrived. */
        void discard();

        /** Throw unless this is a newer version of the running app from the same signer. */
        void verify(File apk, Release release) throws UpdateException;

        /** Replace any earlier attempt. Report back through confirming() and finished(). */
        void install(File apk) throws UpdateException;

        /** Drop the current attempt. Its result must not arrive afterwards. */
        void abandon();

        void log(String message, Throwable error);
    }

    private final Device device;
    private final URL manifest;
    private final Listener listener;
    private State state = State.NOTHING;
    private boolean checking;

    /** Whether someone is waiting for the result of the current check. */
    private boolean asked;

    /** The shortest time between scheduled checks, or 0 without a schedule. */
    private long interval;

    /** Identifies the current download, so that an abandoned one can notice. */
    private int attempt;

    Engine(Device device, URL manifest, Listener listener) {
        this.device = device;
        this.manifest = manifest;
        this.listener = listener;
    }

    synchronized State state() {
        return state;
    }

    private void set(Kind kind, Release release, long done, Reason reason) {
        state = new State(kind, release, done, reason);
        listener.changed(state);
    }

    private void set(Kind kind) {
        set(kind, state.release, 0, Reason.NONE);
    }

    private boolean settled() {
        return state.release == null || state.kind == Kind.AVAILABLE;
    }

    /**
     * Offer again what an earlier check found, without checking. Continue an update whose download
     * outlived the app.
     */
    synchronized void restore() {
        String text = device.manifest();
        if (text == null) return;
        try {
            Release found = parse(text);
            boolean unfinished = found != null && device.fetching(found) && device.canInstall();
            offer(found, false);
            if (unfinished) begin();
            else device.discard();
        } catch (IOException | JSONException error) {
            device.log("Cannot read the last manifest", error);
        }
    }

    /** The app came to the foreground. */
    synchronized void resumed() {
        if (state.kind == Kind.PERMISSION && device.canInstall()) begin();
        else checkIfDue();
    }

    /** Check now if the last check is at least this old, and again whenever that is so. */
    synchronized void checkEvery(long milliseconds) {
        if (milliseconds < 0) throw new IllegalArgumentException("Negative interval");
        interval = milliseconds;
        checkIfDue();
    }

    private void checkIfDue() {
        if (interval == 0) return;
        long age = device.now() - device.checkedAt();
        // A negative age means that the clock was wrong before.
        if ((age < 0 || age >= interval) && settled()) look();
    }

    /**
     * Check now, whatever the schedule, and report the result even if there is nothing to offer.
     */
    synchronized void check() {
        if (asked || !settled()) return;
        asked = true;
        // An update already on offer stays on offer meanwhile.
        if (state.release == null) set(Kind.CHECKING);
        look();
    }

    private void look() {
        if (checking) return;
        checking = true;
        start(this::fetch);
    }

    private void fetch() {
        String text = null;
        try {
            text = Http.text(manifest);
            Release found = parse(text);
            synchronized (this) {
                device.remember(device.now(), text);
                boolean report = finishCheck();
                if (settled()) offer(found, report);
            }
        } catch (IOException | JSONException error) {
            // Being offline is normal and does not use up a scheduled check. A bad answer does.
            if (text != null || error instanceof Http.BadAnswer) {
                device.remember(device.now(), device.manifest());
            }
            synchronized (this) {
                if (finishCheck() && settled()) {
                    set(state.release == null ? Kind.UNREACHABLE : Kind.AVAILABLE);
                }
            }
            device.log("Update check failed", error);
        }
    }

    /** Returns whether someone was waiting for the result. */
    private boolean finishCheck() {
        boolean report = asked;
        checking = asked = false;
        return report;
    }

    private Release parse(String text) throws IOException, JSONException {
        return Release.parse(text, device.versionCode(), device.sdk(), device.abis());
    }

    private void offer(Release found, boolean report) {
        sweep(found);
        if (found != null) set(Kind.AVAILABLE, found, 0, Reason.NONE);
        else if (report) set(Kind.CURRENT, null, 0, Reason.NONE);
        else if (state.kind != Kind.IDLE) set(Kind.IDLE, null, 0, Reason.NONE);
    }

    /** Accept the update, or repeat a step that is waiting for the user. */
    synchronized void install() {
        if (state.release == null
                || state.kind == Kind.DOWNLOADING
                || state.kind == Kind.INSTALLING) return;
        if (device.canInstall()) begin();
        else if (state.kind == Kind.PERMISSION) device.requestPermission();
        else set(Kind.PERMISSION);
    }

    /** Go back to offering the update. Has no effect once Android is installing it. */
    synchronized void cancel() {
        if (settled() || state.kind == Kind.INSTALLING) return;
        attempt++;
        device.abandon();
        device.discard();
        set(Kind.AVAILABLE);
    }

    private void begin() {
        int id = ++attempt;
        Release release = state.release;
        device.abandon();
        set(Kind.DOWNLOADING);
        start(() -> run(id, release));
    }

    private void run(int id, Release release) {
        File apk = new File(device.directory(), release.versionCode + "-" + release.sha256);
        File part = new File(device.directory(), "part-" + id);
        try {
            if (!Http.matches(apk, release)) {
                synchronized (this) {
                    if (id != attempt) return;
                    device.fetch(release);
                }
                if (!device.receive(release, part, done -> progress(id, done))) {
                    stopped(id);
                    return;
                }
                if (!Http.matches(part, release)) {
                    throw new UpdateException(Reason.DAMAGED, "Download does not match", null);
                }
                if (!part.renameTo(apk)) {
                    throw new UpdateException(Reason.STORAGE, "Cannot keep the download", null);
                }
            }
            synchronized (this) {
                if (id != attempt) return;
                device.discard();
                set(Kind.INSTALLING);
            }
            device.verify(apk, release);
            device.install(apk);
        } catch (UpdateException error) {
            device.log("Update failed", error);
            synchronized (this) {
                if (id != attempt) return;
                device.discard();
                set(Kind.FAILED, release, 0, error.reason);
            }
        } finally {
            part.delete();
        }
    }

    /** The download is gone. Unless that was cancel(), the user removed it through Android. */
    private synchronized void stopped(int id) {
        if (id != attempt) return;
        device.discard();
        set(Kind.AVAILABLE);
    }

    private synchronized boolean progress(int id, long done) {
        if (id != attempt) return false;
        // Redraw about a hundred times, however large the package is.
        long step = Math.max(1, state.release.size / 100);
        if (done / step != state.done / step) {
            set(Kind.DOWNLOADING, state.release, done, Reason.NONE);
        }
        return true;
    }

    /** Android wants the user to confirm. */
    synchronized void confirming() {
        if (state.kind == Kind.INSTALLING) set(Kind.CONFIRMING);
    }

    /** The attempt ended without replacing the app. NONE means the user said no. */
    synchronized void finished(Reason reason) {
        if (state.kind != Kind.INSTALLING && state.kind != Kind.CONFIRMING) return;
        if (reason == Reason.NONE) set(Kind.AVAILABLE);
        else set(Kind.FAILED, state.release, 0, reason);
    }

    /** Remove packages that are installed already or were superseded. */
    private void sweep(Release keep) {
        File[] files = device.directory().listFiles();
        if (files == null) return;
        for (File file : files) {
            String name = file.getName();
            if (name.startsWith("part-")) continue;
            if (keep == null || !name.equals(keep.versionCode + "-" + keep.sha256)) file.delete();
        }
    }

    private static void start(Runnable work) {
        Thread thread = new Thread(work, "updater");
        thread.setDaemon(true);
        thread.start();
    }
}
