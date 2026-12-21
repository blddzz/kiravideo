package io.github.kiravideo.video;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;

/** Read model SQL shared by the primary and the explicitly selected catalog replica. */
@Repository
public class VideoReadQueries {
    private static final String READINESS =
            """
            (:ai AND s.track_id IS NOT NULL) AS ai_ready,
            (:questions AND t.index_version IS NOT NULL) AS questions_ready
            """;
    private static final String AI_METADATA =
            """
            LEFT JOIN video_subtitle_tracks t ON t.id = v.current_subtitle_track_id
            LEFT JOIN video_ai_summary s ON s.track_id = t.id
            """;
    private static final String CATALOG_VIEW =
            """
            SELECT v.id, v.author_id, v.title, v.description, v.status,
                   v.source_upload_id IS NOT NULL AS source_ready,
                   v.hls_prefix IS NOT NULL AS hls_ready,
                   v.subtitle_state = 'READY' AS subtitle_ready, v.subtitle_state,
                   v.created_at, v.updated_at,
            """
                    + READINESS;
    private static final String CATALOG_REVISION = "SELECT v.id, v.updated_at, " + READINESS;
    private static final String DETAIL_HINT =
            """
            SELECT v.id, v.updated_at, v.status, draft.owned,
                   CASE WHEN draft.owned THEN v.author_id END AS author_id,
                   CASE WHEN draft.owned THEN v.title END AS title,
                   CASE WHEN draft.owned THEN v.description END AS description,
                   draft.owned AND v.source_upload_id IS NOT NULL AS source_ready,
                   draft.owned AND v.hls_prefix IS NOT NULL AS hls_ready,
                   draft.owned AND v.subtitle_state = 'READY' AS subtitle_ready,
                   CASE WHEN draft.owned THEN v.subtitle_state END AS subtitle_state,
                   CASE WHEN draft.owned THEN v.created_at END AS created_at,
            """
                    + READINESS
                    + """
            FROM videos v
            JOIN LATERAL (SELECT v.status <> 'PUBLISHED' AND v.author_id <=> :viewer AS owned) draft ON TRUE
            """
                    + AI_METADATA
                    + "WHERE v.id = :id AND v.deleted_at IS NULL";

    private final JdbcClient jdbc;

    public VideoReadQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public DetailHint detailHint(long id, Long viewer, boolean ai, boolean questions) {
        return jdbc.sql(DETAIL_HINT)
                .param("id", id)
                .param("viewer", viewer, Types.BIGINT)
                .param("ai", ai)
                .param("questions", questions)
                .query(
                        (row, index) ->
                                new DetailHint(
                                        "PUBLISHED".equals(row.getString("status")),
                                        row.getBoolean("owned") ? view(row) : null,
                                        revision(row)))
                .optional()
                .orElse(null);
    }

    public CatalogPage catalog(CatalogQuery query, boolean ai, boolean questions) {
        return CatalogPage.fromRows(
                catalog(CATALOG_VIEW, query, List.of(), ai, questions, (row, index) -> view(row)));
    }

    public List<Revision> catalogHints(
            CatalogQuery query, List<Long> ids, boolean ai, boolean questions) {
        return catalog(CATALOG_REVISION, query, ids, ai, questions, (row, index) -> revision(row));
    }

    private <T> List<T> catalog(
            String select,
            CatalogQuery query,
            List<Long> ids,
            boolean ai,
            boolean questions,
            RowMapper<T> mapper) {
        var sql =
                new StringBuilder(select)
                        .append("FROM videos v\n")
                        .append(AI_METADATA)
                        .append("WHERE v.status = 'PUBLISHED' AND v.deleted_at IS NULL");
        var parameters = new LinkedHashMap<String, Object>();
        parameters.put("ai", ai);
        parameters.put("questions", questions);
        if (query.before() != null) {
            sql.append(" AND v.id < :before");
            parameters.put("before", query.before());
        }
        if (query.captionsOnly()) {
            sql.append(" AND v.subtitle_state = 'READY'");
        }
        if (!query.keyword().isEmpty()) {
            sql.append(
                    " AND (v.title LIKE :literal ESCAPE '!' OR v.description LIKE :literal ESCAPE '!')");
            parameters.put(
                    "literal",
                    "%"
                            + query.keyword()
                                    .replace("!", "!!")
                                    .replace("%", "!%")
                                    .replace("_", "!_")
                            + "%");
        }
        if (!ids.isEmpty()) {
            sql.append(" AND v.id IN (:ids)");
            parameters.put("ids", ids);
        }
        sql.append(" ORDER BY v.id DESC LIMIT ").append(CatalogPage.SIZE + 1);
        return jdbc.sql(sql.toString()).params(parameters).query(mapper).list();
    }

    private static VideoView view(ResultSet row) throws SQLException {
        return new VideoView(
                row.getLong("id"),
                row.getLong("author_id"),
                row.getString("title"),
                row.getString("description"),
                row.getString("status"),
                row.getBoolean("source_ready"),
                row.getBoolean("hls_ready"),
                row.getBoolean("subtitle_ready"),
                row.getString("subtitle_state"),
                row.getBoolean("ai_ready"),
                row.getBoolean("questions_ready"),
                row.getObject("created_at", LocalDateTime.class),
                row.getObject("updated_at", LocalDateTime.class));
    }

    private static Revision revision(ResultSet row) throws SQLException {
        return new Revision(
                row.getLong("id"),
                row.getObject("updated_at", LocalDateTime.class),
                row.getBoolean("ai_ready"),
                row.getBoolean("questions_ready"));
    }

    public record DetailHint(boolean published, VideoView draft, Revision revision) {}

    public record Revision(
            long id, LocalDateTime updatedAt, boolean aiReady, boolean questionsReady) {}
}
