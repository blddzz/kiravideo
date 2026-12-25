package io.github.kiravideo.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.kiravideo.infra.database.PrimaryReadBudget;
import io.github.kiravideo.video.cache.CatalogResponses;
import io.github.kiravideo.video.cache.PublicVideoDetails;
import io.github.kiravideo.video.cache.VideoIdAdmission;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.Optional;

class VideoAccessTest {
    private final VideoMapper videos = mock(VideoMapper.class);
    private final VideoIdAdmission bloom = mock(VideoIdAdmission.class);
    private final PrimaryReadBudget reads = new PrimaryReadBudget(new SimpleMeterRegistry(), 6, 10);
    private final VideoAccess access =
            new VideoAccess(videos, mock(VideoLocks.class), reads, bloom);

    @Test
    void draftDeletedAndAbsentUseTheSamePlain404ButOnlyRealMissesReachBloom() {
        var draft = new VideoRow();
        draft.authorId = 7L;
        draft.status = "DRAFT";
        var deleted = new VideoRow();
        deleted.deletedAt = LocalDateTime.of(2026, 12, 7, 12, 0);
        when(videos.selectById(1L)).thenReturn(draft);
        when(videos.selectById(2L)).thenReturn(deleted);

        assertThat(access.requireVisible(1, 7L)).isSameAs(draft);
        for (long id : new long[] {1, 2, 3}) {
            assertThatThrownBy(() -> access.requireVisible(id, 8L))
                    .isExactlyInstanceOf(ResponseStatusException.class)
                    .hasMessage(VideoAccess.notFound().getMessage());
        }
        verify(bloom, never()).rememberMissing(1L);
        verify(bloom).rememberMissing(2L);
        verify(bloom).rememberMissing(3L);
    }

    @Test
    void draftAuthorHintCannotAuthorizeAPreviewAfterDeletion() {
        var deleted = new VideoRow();
        deleted.deletedAt = LocalDateTime.of(2026, 12, 7, 12, 0);
        when(videos.selectById(42L)).thenReturn(deleted);
        var views = mock(VideoViews.class);
        var readQueries = mock(VideoReadQueries.class);
        var readiness = mock(VideoAiReadiness.class);
        when(readiness.enabled()).thenReturn(true);
        when(readiness.questionsAvailable()).thenReturn(true);
        when(readQueries.publicSnapshot(42L, true, true))
                .thenReturn(Optional.of(new VideoReadQueries.SnapshotLookup.DraftRow(7L)));
        PublicVideoDetails shared =
                (id, guest, load) -> {
                    var result = load.get();
                    assertThat(result).isEqualTo(new PublicVideoDetails.Draft(7L));
                    return result;
                };
        var queries =
                new VideoQueryService(
                        videos,
                        access,
                        views,
                        readQueries,
                        readiness,
                        shared,
                        mock(CatalogResponses.class),
                        reads);

        assertThatThrownBy(() -> queries.detail(42, 7L))
                .isExactlyInstanceOf(ResponseStatusException.class)
                .hasMessage(VideoAccess.notFound().getMessage());
        verify(readQueries).publicSnapshot(42L, true, true);
        verify(videos).selectById(42L);
        verify(bloom).requirePossible(42L);
        verify(bloom).rememberMissing(42L);
        verifyNoInteractions(views);
    }

    @Test
    void nonAuthorDraftAndCacheBypassEachReadPrimaryOnceWithSingleBloomAdmission() {
        var views = mock(VideoViews.class);
        var readQueries = mock(VideoReadQueries.class);
        var readiness = mock(VideoAiReadiness.class);
        when(readQueries.publicSnapshot(10L, false, false))
                .thenReturn(Optional.of(new VideoReadQueries.SnapshotLookup.DraftRow(7L)));
        PublicVideoDetails cached = (id, guest, load) -> load.get();
        var cachedQueries =
                new VideoQueryService(
                        videos,
                        access,
                        views,
                        readQueries,
                        readiness,
                        cached,
                        mock(CatalogResponses.class),
                        reads);

        assertThatThrownBy(() -> cachedQueries.readable(10L, 8L))
                .isExactlyInstanceOf(ResponseStatusException.class)
                .hasMessage(VideoAccess.notFound().getMessage());
        verify(bloom).requirePossible(10L);
        verify(readQueries).publicSnapshot(10L, false, false);
        verifyNoInteractions(videos, views);

        var draft = new VideoRow();
        draft.authorId = 7L;
        draft.status = "DRAFT";
        when(videos.selectById(11L)).thenReturn(draft);
        PublicVideoDetails bypass = (id, guest, load) -> PublicVideoDetails.Status.BYPASS;
        var uncachedQueries =
                new VideoQueryService(
                        videos,
                        access,
                        views,
                        readQueries,
                        readiness,
                        bypass,
                        mock(CatalogResponses.class),
                        reads);

        assertThatThrownBy(() -> uncachedQueries.readable(11L, 8L))
                .isExactlyInstanceOf(ResponseStatusException.class)
                .hasMessage(VideoAccess.notFound().getMessage());
        verify(bloom).requirePossible(11L);
        verify(videos).selectById(11L);
        verify(bloom, never()).rememberMissing(10L);
        verify(bloom, never()).rememberMissing(11L);
    }
}
