package io.github.alexgorbatchev.updater;

final class UpdateException extends Exception {
    private static final long serialVersionUID = 1;
    final transient State.Reason reason;

    UpdateException(State.Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }
}
