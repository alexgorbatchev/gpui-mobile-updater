package io.github.alexgorbatchev.updater;

/** What the app should show. States about a release carry it. The others have none. */
public final class State {
    /** Rust reads these by ordinal. Keep both lists in the same order as {@code src/state.rs}. */
    public enum Kind {
        /** Nothing to show: no release is known, and nobody asked for a check. */
        IDLE,
        AVAILABLE,
        /** Android has to allow installs from this app first. */
        PERMISSION,
        DOWNLOADING,
        /** Verifying and handing over to Android, which closes the app. */
        INSTALLING,
        /** Android is asking the user to confirm. */
        CONFIRMING,
        FAILED,
        /** Looking for a release because the app asked for a check. */
        CHECKING,
        /** That check found nothing newer. */
        CURRENT,
        /** That check got no usable answer. */
        UNREACHABLE
    }

    public enum Reason {
        NONE,
        NETWORK,
        STORAGE,
        /** The download differs from what the release promised. */
        DAMAGED,
        /** The package is not a newer version of this app, signed with the same key. */
        REJECTED,
        /** Device policy or a security scanner refused it. */
        BLOCKED,
        /** The device cannot run it, or the app lacks the key to open it. */
        INCOMPATIBLE,
        /** Android refused without a cause listed above. */
        SYSTEM
    }

    static final State NOTHING = new State(Kind.IDLE, null, 0, Reason.NONE);

    public final Kind kind;
    public final Release release;

    /** Bytes received so far while downloading. */
    public final long done;

    public final Reason reason;

    State(Kind kind, Release release, long done, Reason reason) {
        this.kind = kind;
        this.release = release;
        this.done = done;
        this.reason = reason;
    }
}
