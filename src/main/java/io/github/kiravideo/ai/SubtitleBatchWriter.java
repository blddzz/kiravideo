package io.github.kiravideo.ai;

import io.github.kiravideo.ai.SubtitleRepository.RawSegment;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Repository
class SubtitleBatchWriter {
    private static final int BATCH_SIZE = 256;
    private static final int MYSQL_CHECK_CONSTRAINT_VIOLATED = 3819;
    private static final String INSERT =
            """
            INSERT INTO video_subtitle_segments (track_id, segment_order, subtitle_text, start_ms, end_ms)
            VALUES
            """;

    private final JdbcClient jdbc;

    SubtitleBatchWriter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(long trackId, List<RawSegment> transcript) {
        var transcriptRows = transcript.iterator();
        for (int start = 0; start < transcript.size(); start += BATCH_SIZE) {
            int end = Math.min(start + BATCH_SIZE, transcript.size());
            var parameters = new ArrayList<Object>((end - start) * 5);
            for (int order = start; order < end; order++) {
                var row = transcriptRows.next();
                Collections.addAll(
                        parameters, trackId, order, row.text(), row.startMs(), row.endMs());
            }
            String rows = String.join(", ", Collections.nCopies(end - start, "(?, ?, ?, ?, ?)"));
            try {
                jdbc.sql(INSERT + rows).params(parameters).update();
            } catch (UncategorizedSQLException unknown) {
                // MySQL's CHECK violations use HY000, which the default translator cannot
                // categorize.
                if (unknown.getSQLException().getErrorCode() == MYSQL_CHECK_CONSTRAINT_VIOLATED) {
                    throw new DataIntegrityViolationException(
                            "Subtitle segment violates a database constraint", unknown);
                }
                throw unknown;
            }
        }
    }
}
