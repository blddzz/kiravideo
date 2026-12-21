package io.github.kiravideo.media;

import io.github.kiravideo.account.AccountIdentity;
import io.github.kiravideo.account.SessionViewers;
import io.github.kiravideo.video.VideoAccess;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.security.Principal;

@RestController
@Profile("!worker")
class VideoEventController {
    private final VideoAccess videos;
    private final VideoEventBroadcaster events;
    private final SessionViewers sessions;

    VideoEventController(
            VideoAccess videos, VideoEventBroadcaster events, SessionViewers sessions) {
        this.videos = videos;
        this.events = events;
        this.sessions = sessions;
    }

    @GetMapping(path = "/api/videos/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> subscribe(
            @PathVariable long id, Principal principal, HttpServletRequest request) {
        var video = videos.requireVisible(id, AccountIdentity.userId(principal));
        var emitter = events.subscribe(id, video, sessions.watch(request.getSession(false)));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("X-Accel-Buffering", "no")
                .body(emitter);
    }
}
