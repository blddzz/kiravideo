package io.github.kiravideo.video;

import io.github.kiravideo.account.AccountIdentity;
import io.github.kiravideo.infra.web.CriticalWrite;

import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.security.Principal;
import java.util.List;

@RestController
@RequestMapping("/api")
@Profile("!worker")
class VideoController {

    private final VideoQueryService queries;
    private final VideoCommandService commands;
    private final VideoCovers covers;

    VideoController(VideoQueryService queries, VideoCommandService commands, VideoCovers covers) {
        this.queries = queries;
        this.commands = commands;
        this.covers = covers;
    }

    @GetMapping(path = "/videos", params = "!page", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> catalog() {
        return json(queries.catalogJson(null, "", false, false));
    }

    @GetMapping(path = "/videos", params = "page", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> catalogPage(
            @RequestParam(required = false) Long before,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "false") boolean captions) {
        return json(queries.catalogJson(before, q, captions, true));
    }

    private static ResponseEntity<byte[]> json(byte[] body) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    @GetMapping("/videos/{id}")
    VideoView detail(@PathVariable long id, Principal principal) {
        return queries.detail(id, AccountIdentity.userId(principal));
    }

    @GetMapping(path = "/videos/{id}/cover", produces = MediaType.IMAGE_JPEG_VALUE)
    ResponseEntity<byte[]> cover(@PathVariable long id, Principal principal) {
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.noStore())
                .body(covers.read(id, AccountIdentity.userId(principal)));
    }

    @GetMapping("/me/videos")
    List<VideoView> owned(Principal principal) {
        return queries.owned(AccountIdentity.requireUserId(principal));
    }

    @CriticalWrite
    @PostMapping(path = "/videos", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    VideoView create(@RequestBody VideoInput body, Principal principal) {
        return commands.create(
                AccountIdentity.requireUserId(principal), body.title(), body.description(), null);
    }

    @CriticalWrite
    @PostMapping(path = "/videos", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    VideoView createWithCover(
            @RequestPart("video") VideoInput body,
            @RequestPart("cover") MultipartFile cover,
            Principal principal) {
        long userId = AccountIdentity.requireUserId(principal);
        return commands.create(
                userId, body.title(), body.description(), VideoCovers.normalize(cover));
    }

    @CriticalWrite
    @PatchMapping("/videos/{id}")
    VideoView edit(@PathVariable long id, @RequestBody VideoInput body, Principal principal) {
        return commands.edit(
                id, AccountIdentity.requireUserId(principal), body.title(), body.description());
    }

    @CriticalWrite
    @PostMapping("/videos/{id}/publish")
    VideoView publish(@PathVariable long id, Principal principal) {
        return commands.changePublication(id, AccountIdentity.requireUserId(principal), true);
    }

    @CriticalWrite
    @PostMapping("/videos/{id}/unpublish")
    VideoView unpublish(@PathVariable long id, Principal principal) {
        return commands.changePublication(id, AccountIdentity.requireUserId(principal), false);
    }

    @CriticalWrite
    @DeleteMapping("/videos/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable long id, Principal principal) {
        commands.delete(id, AccountIdentity.requireUserId(principal));
    }

    private record VideoInput(String title, String description) {}
}
