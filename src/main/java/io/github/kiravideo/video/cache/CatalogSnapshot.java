package io.github.kiravideo.video.cache;

import io.github.kiravideo.video.CatalogPage;
import io.github.kiravideo.video.VideoReadQueries.Revision;
import io.github.kiravideo.video.VideoView;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;

/** Public candidate membership; permissions are checked on the primary before reusing positive results. */
public record CatalogSnapshot(List<Entry> entries, boolean more) {
    public CatalogSnapshot {
        entries = List.copyOf(entries);
    }

    public static CatalogSnapshot hints(List<Revision> rows) {
        return new CatalogSnapshot(
                rows.stream()
                        .limit(CatalogPage.SIZE)
                        .map(
                                row ->
                                        new Entry(
                                                row.id(),
                                                row.updatedAt(),
                                                row.aiReady(),
                                                row.questionsReady()))
                        .toList(),
                rows.size() > CatalogPage.SIZE);
    }

    public static CatalogSnapshot page(CatalogPage page) {
        return new CatalogSnapshot(
                page.items().stream()
                        .map(
                                row ->
                                        new Entry(
                                                row.id(),
                                                row.updatedAt(),
                                                row.aiReady(),
                                                row.questionsReady()))
                        .toList(),
                page.nextCursor() != null);
    }

    public static String videoFingerprint(Revision revision) {
        return videoFingerprint(
                revision.id(), revision.updatedAt(), revision.aiReady(), revision.questionsReady());
    }

    public static String videoFingerprint(VideoView view) {
        return videoFingerprint(view.id(), view.updatedAt(), view.aiReady(), view.questionsReady());
    }

    private static String videoFingerprint(
            long id, LocalDateTime updatedAt, boolean aiReady, boolean questionsReady) {
        return hash(id + "/" + updatedAt + "/" + aiReady + "/" + questionsReady);
    }

    String fingerprint() {
        var input = new StringBuilder(1024).append(more).append('|');
        entries.forEach(
                row ->
                        input.append(row.id())
                                .append('/')
                                .append(row.updatedAt())
                                .append('/')
                                .append(row.aiReady())
                                .append('/')
                                .append(row.questionsReady())
                                .append(';'));
        return hash(input.toString());
    }

    static String hash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    boolean valid() {
        return entries.size() <= CatalogPage.SIZE
                && (!more || entries.size() == CatalogPage.SIZE)
                && entries.stream().allMatch(row -> row.id() > 0 && row.updatedAt() != null)
                && entries.stream().map(Entry::id).distinct().count() == entries.size();
    }

    public record Entry(
            long id, LocalDateTime updatedAt, boolean aiReady, boolean questionsReady) {}
}
