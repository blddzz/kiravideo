package io.github.kiravideo.upload;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kiravideo.infra.storage.ObjectStorage;

import org.junit.jupiter.api.Test;

import java.time.Instant;

class UploadSessionTest {

    private static final long PART_SIZE = 8L * 1024 * 1024;

    private static UploadSession session(long fileSize, long partSize) {
        return new UploadSession(
                1L,
                10L,
                fileSize,
                "a".repeat(64),
                partSize,
                "originals/10/test.mp4",
                "storage-upload-1",
                UploadSession.Status.UPLOADING,
                Instant.parse("2026-12-08T00:00:00Z"),
                true);
    }

    @Test
    void computesPartCountAndLengthsForExactAndUnevenFinalParts() {
        var exact = session(2 * PART_SIZE, PART_SIZE);
        assertThat(exact.partCount()).isEqualTo(2);
        assertThat(exact.partLength(1)).isEqualTo(PART_SIZE);
        assertThat(exact.partLength(2)).isEqualTo(PART_SIZE);

        var uneven = session(2 * PART_SIZE + 37, PART_SIZE);
        assertThat(uneven.partCount()).isEqualTo(3);
        assertThat(uneven.partLength(1)).isEqualTo(PART_SIZE);
        assertThat(uneven.partLength(2)).isEqualTo(PART_SIZE);
        assertThat(uneven.partLength(3)).isEqualTo(37L);

        var smallSinglePart = session(3L, PART_SIZE);
        assertThat(smallSinglePart.partCount()).isEqualTo(1);
        assertThat(smallSinglePart.partLength(1)).isEqualTo(3L);
    }

    @Test
    void validatesPartNumberBoundsAndExpectedPartSize() {
        var session = session(2 * PART_SIZE + 37, PART_SIZE);

        assertThat(session.isValidPart(new ObjectStorage.Part(1, PART_SIZE, "e1"))).isTrue();
        assertThat(session.isValidPart(new ObjectStorage.Part(2, PART_SIZE, "e2"))).isTrue();
        assertThat(session.isValidPart(new ObjectStorage.Part(3, 37L, "e3"))).isTrue();

        assertThat(session.isValidPart(null)).isFalse();
        assertThat(session.isValidPart(new ObjectStorage.Part(0, PART_SIZE, "e0"))).isFalse();
        assertThat(session.isValidPart(new ObjectStorage.Part(-1, PART_SIZE, "e-1"))).isFalse();
        assertThat(session.isValidPart(new ObjectStorage.Part(4, 37L, "e4"))).isFalse();
        assertThat(session.isValidPart(new ObjectStorage.Part(1, PART_SIZE - 1, "e1-short")))
                .isFalse();
        assertThat(session.isValidPart(new ObjectStorage.Part(3, 36L, "e3-short"))).isFalse();
        assertThat(session.isValidPart(new ObjectStorage.Part(3, 38L, "e3-long"))).isFalse();
        assertThat(session.isValidPart(new ObjectStorage.Part(3, PART_SIZE, "e3-full"))).isFalse();
    }
}
