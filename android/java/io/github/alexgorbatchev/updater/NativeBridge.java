package io.github.alexgorbatchev.updater;

import android.app.Activity;

/** Connects an {@link Updater} to the Rust crate, which registers {@link #changed}. */
final class NativeBridge {
    private NativeBridge() {}

    static Updater start(Activity activity) {
        return new Updater(activity, NativeBridge::forward);
    }

    private static void forward(State state) {
        Release release = state.release;
        changed(
                state.kind.ordinal(),
                state.reason.ordinal(),
                state.done,
                release == null ? 0 : release.size,
                release == null ? "" : release.versionName,
                release == null ? "" : Note.join(release.notes));
    }

    private static native void changed(
            int kind, int reason, long done, long size, String version, String notes);
}
