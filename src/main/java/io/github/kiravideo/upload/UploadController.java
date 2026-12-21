package io.github.kiravideo.upload;

import io.github.kiravideo.account.AccountIdentity;
import io.github.kiravideo.infra.web.CriticalWrite;
import io.github.kiravideo.media.MediaLimits;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.time.Instant;
import java.util.List;

@RestController
@Profile("!worker")
class UploadController {

    private final UploadSessionService sessions;
    private final UploadMergeService merges;
    private final UploadSettings settings;
    private final MediaLimits media;

    UploadController(
            UploadSessionService sessions,
            UploadMergeService merges,
            UploadSettings settings,
            MediaLimits media) {
        this.sessions = sessions;
        this.merges = merges;
        this.settings = settings;
        this.media = media;
    }

    @GetMapping("/api/uploads/limits")
    UploadLimits limits() {
        return new UploadLimits(settings.maxBytes(), media.maxDuration().toSeconds());
    }

    @CriticalWrite
    @PostMapping("/api/videos/{id}/uploads")
    ResponseEntity<UploadView> create(
            @PathVariable long id, @Valid @RequestBody CreateRequest request, Principal principal) {
        var session =
                sessions.create(
                        id,
                        AccountIdentity.requireUserId(principal),
                        request.requestKey(),
                        request.fileSize(),
                        request.sha256());
        var status =
                switch (session.status()) {
                    case INITIALIZING, MERGING -> HttpStatus.ACCEPTED;
                    case UPLOADING -> HttpStatus.CREATED;
                    default -> HttpStatus.OK;
                };
        return ResponseEntity.status(status).body(UploadView.from(session, List.of()));
    }

    @GetMapping("/api/uploads/{id}")
    UploadView get(@PathVariable long id, Principal principal) {
        return UploadView.from(
                sessions.get(id, AccountIdentity.requireUserId(principal)), List.of());
    }

    @GetMapping("/api/uploads/{id}/parts")
    PartsView parts(@PathVariable long id, Principal principal) {
        return new PartsView(
                sessions.parts(id, AccountIdentity.requireUserId(principal)).stream()
                        .map(part -> new UploadedPart(part.partNumber(), part.size()))
                        .toList());
    }

    @GetMapping("/api/uploads/{id}/progress")
    UploadProgress progress(
            @PathVariable long id,
            Principal principal,
            @RequestParam(defaultValue = "false") boolean refresh) {
        return sessions.progress(id, AccountIdentity.requireUserId(principal), refresh);
    }

    @PostMapping("/api/uploads/{id}/parts/presign")
    ResponseEntity<UploadSessionService.PartSignature> presign(
            @PathVariable long id, @Valid @RequestBody PartRequest request, Principal principal) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(
                        sessions.sign(
                                id,
                                AccountIdentity.requireUserId(principal),
                                request.partNumber()));
    }

    @CriticalWrite
    @PostMapping("/api/uploads/{id}/complete")
    ResponseEntity<UploadView> complete(
            @PathVariable long id,
            Principal principal,
            @RequestHeader(name = "Prefer", defaultValue = "") String preference) {
        long userId = AccountIdentity.requireUserId(principal);
        var result =
                "respond-async".equalsIgnoreCase(preference.strip())
                        ? merges.queueCompletion(id, userId)
                        : merges.complete(id, userId);
        var status =
                switch (result.session().status()) {
                    case COMPLETED -> HttpStatus.OK;
                    case INITIALIZING, MERGING -> HttpStatus.ACCEPTED;
                    default -> HttpStatus.CONFLICT;
                };
        return ResponseEntity.status(status)
                .body(UploadView.from(result.session(), result.missingParts()));
    }

    @CriticalWrite
    @DeleteMapping("/api/uploads/{id}")
    UploadView cancel(@PathVariable long id, Principal principal) {
        return UploadView.from(
                sessions.cancel(id, AccountIdentity.requireUserId(principal)), List.of());
    }

    record CreateRequest(
            @NotNull @Pattern(regexp = "[A-Za-z0-9._-]{1,96}") String requestKey,
            @Positive long fileSize,
            @NotNull @Pattern(regexp = "[A-Fa-f0-9]{64}") String sha256) {}

    record PartRequest(@Positive int partNumber) {}

    record UploadLimits(long maxBytes, long maxDurationSeconds) {}

    record UploadedPart(int partNumber, long size) {}

    record PartsView(List<UploadedPart> parts) {}

    record UploadView(
            long id,
            long videoId,
            long fileSize,
            String sha256,
            long partSize,
            String status,
            Instant expiresAt,
            List<Integer> missingParts) {
        static UploadView from(UploadSession session, List<Integer> missing) {
            return new UploadView(
                    session.id(),
                    session.videoId(),
                    session.fileSize(),
                    session.sha256(),
                    session.partSize(),
                    session.status().name(),
                    session.expiresAt(),
                    missing);
        }
    }
}
