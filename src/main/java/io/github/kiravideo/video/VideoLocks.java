package io.github.kiravideo.video;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Call before acquiring any upload-session or task-row lock for this video. */
@Repository
public class VideoLocks {
    private final JdbcClient jdbc;

    public VideoLocks(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public VideoRow lockActive(long id) {
        return jdbc.sql("SELECT * FROM videos WHERE id = ? AND deleted_at IS NULL FOR UPDATE")
                .param(id)
                .query(VideoRow.class)
                .optional()
                .orElseThrow(VideoAccess::notFound);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public CurrentVersion lockCurrent(long id, Input input, long version) {
        String column =
                switch (input) {
                    case SOURCE -> "source_upload_id";
                    case SUBTITLES -> "current_subtitle_track_id";
                };
        return jdbc.sql(
                        "SELECT status FROM videos WHERE id = ? AND deleted_at IS NULL AND "
                                + column
                                + " = ? FOR UPDATE")
                .params(id, version)
                .query(
                        (row, index) ->
                                new CurrentVersion("PUBLISHED".equals(row.getString("status"))))
                .optional()
                .orElse(null);
    }

    public enum Input {
        SOURCE,
        SUBTITLES
    }

    public record CurrentVersion(boolean published) {}
}
