package io.github.alexgorbatchev.updater;

import io.github.alexgorbatchev.updater.State.Kind;
import io.github.alexgorbatchev.updater.State.Reason;

import org.json.JSONException;

import java.io.File;
import java.io.IOException;
import java.net.URL;

/** The update flow, without Android. Safe to call from any thread. */
final class Engine {
    static final long RECHECK_MS = 60 * 60 * 1000;

    interface Listener {
        /** Called in order, on whichever thread caused the change. Must not block. */
        void changed(State state);
    }

    interface Device {
        long versionCode();

        int sdk();

        /** Supported ABIs, best first. */
        String[] abis();

        /** Private, disposable storage used by nothing else. */
        File directory();

        /** Milliseconds from a clock that only moves forward. */
        long now();

        boolean canInstall();

        /** Open the settings screen that allows installs from this app. */
        void requestPermission();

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
    private boolean checked;
    private long checkedAt;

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
        return state.kind == Kind.IDLE || state.kind == Kind.AVAILABLE;
    }

    /** The app came to the foreground. */
    synchronized void resumed() {
        if (state.kind == Kind.PERMISSION && device.canInstall()) begin();
        else if (!checked || device.now() - checkedAt >= RECHECK_MS) check();
    }

    synchronized void check() {
        if (checking || !settled()) return;
        checking = true;
        start(this::fetch);
    }

    private void fetch() {
        try {
            Release found =
                    Release.parse(
                            Http.text(manifest), device.versionCode(), device.sdk(), device.abis());
            synchronized (this) {
                checked = true;
                checkedAt = device.now();
                if (!settled()) return;
                sweep(found);
                if (found != null) set(Kind.AVAILABLE, found, 0, Reason.NONE);
                else if (state.kind != Kind.IDLE) set(Kind.IDLE, null, 0, Reason.NONE);
            }
        } catch (IOException | JSONException error) {
            // Being offline is normal. Try again the next time the app opens.
            device.log("Update check failed", error);
        } finally {
            synchronized (this) {
                checking = false;
            }
        }
    }

    /** Accept the update, or repeat a step that is waiting for the user. */
    synchronized void install() {
        switch (state.kind) {
            case IDLE:
            case DOWNLOADING:
            case INSTALLING:
                return;
            default:
        }
        if (device.canInstall()) begin();
        else if (state.kind == Kind.PERMISSION) device.requestPermission();
        else set(Kind.PERMISSION);
    }

    /** Go back to offering the update. Has no effect once Android is installing it. */
    synchronized void cancel() {
        if (settled() || state.kind == Kind.INSTALLING) return;
        attempt++;
        device.abandon();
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
                if (!Http.download(release, part, done -> progress(id, done))) return;
                if (!part.renameTo(apk)) {
                    throw new UpdateException(Reason.STORAGE, "Cannot keep the download", null);
                }
            }
            synchronized (this) {
                if (id != attempt) return;
                set(Kind.INSTALLING);
            }
            device.verify(apk, release);
            device.install(apk);
        } catch (UpdateException error) {
            device.log("Update failed", error);
            synchronized (this) {
                if (id == attempt) set(Kind.FAILED, release, 0, error.reason);
            }
        } finally {
            part.delete();
        }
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
