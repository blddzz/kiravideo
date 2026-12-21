package io.github.kiravideo.task;

public enum TaskType {
    TRANSCODE,
    TRANSCRIBE,
    SUMMARIZE,
    INDEX_SUBTITLES;

    boolean usesSourceUpload() {
        return this == TRANSCODE || this == TRANSCRIBE;
    }
}
