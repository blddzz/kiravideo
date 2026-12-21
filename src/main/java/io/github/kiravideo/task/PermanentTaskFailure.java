package io.github.kiravideo.task;

public final class PermanentTaskFailure extends Exception {

    private final String code;

    public PermanentTaskFailure(String code) {
        super(code);
        if (!code.matches("[A-Z][A-Z0-9_]{0,63}")) {
            throw new IllegalArgumentException(
                    "Task failure code must contain uppercase letters, digits and underscores");
        }
        this.code = code;
    }

    String code() {
        return code;
    }
}
