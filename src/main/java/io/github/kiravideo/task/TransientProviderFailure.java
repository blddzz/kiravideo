package io.github.kiravideo.task;

public final class TransientProviderFailure extends RuntimeException {
    public TransientProviderFailure(String code, Throwable cause) {
        super(code, cause);
    }
}
