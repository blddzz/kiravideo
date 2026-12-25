package io.github.kiravideo.media;

import io.github.kiravideo.account.AccountIdentity;
import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.video.VideoQueryService;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Instant;
import java.util.Set;
import java.util.regex.Pattern;

@RestController
@Profile("!worker")
@EnableConfigurationProperties(MediaSettings.class)
class PlaybackController {

    private static final String MASTER = "master.m3u8";
    private static final Set<String> VARIANTS = Set.of("high.m3u8", "mid.m3u8", "low.m3u8");
    private static final Pattern SEGMENT = Pattern.compile("(?:high|mid|low)-[0-9]{5,}\\.ts");
    private static final MediaType HLS = MediaType.parseMediaType("application/vnd.apple.mpegurl");
    private static final int MAX_PLAYLIST_BYTES = 256 * 1024;

    private final VideoQueryService videos;
    private final ObjectStorage storage;
    private final MediaSettings settings;

    PlaybackController(VideoQueryService videos, ObjectStorage storage, MediaSettings settings) {
        this.videos = videos;
        this.storage = storage;
        this.settings = settings;
    }

    @GetMapping("/api/videos/{id}/playback")
    ResponseEntity<Playback> playback(@PathVariable long id, Principal principal) {
        requireHls(id, principal);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(
                        new Playback(
                                "/api/videos/" + id + "/hls/master.m3u8",
                                Instant.now().plus(settings.segmentSignature())));
    }

    @GetMapping("/api/videos/{id}/hls/{playlist}")
    ResponseEntity<String> playlist(
            @PathVariable long id, @PathVariable String playlist, Principal principal) {
        String prefix = requireHls(id, principal);
        if (!playlist.equals(MASTER) && !VARIANTS.contains(playlist)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "播放列表不存在");
        }
        String input;
        try (var contents = storage.open(prefix + playlist)) {
            byte[] data = contents.readNBytes(MAX_PLAYLIST_BYTES + 1);
            if (data.length > MAX_PLAYLIST_BYTES) {
                throw new IOException("Playlist exceeds size limit");
            }
            input = new String(data, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法读取播放列表");
        }
        StringBuilder signed = new StringBuilder();
        for (String line : input.lines().toList()) {
            if (line.isBlank() || line.startsWith("#") && !line.contains("URI=")) {
                signed.append(line);
            } else if (playlist.equals(MASTER) && VARIANTS.contains(line)) {
                signed.append(line);
            } else if (!playlist.equals(MASTER) && SEGMENT.matcher(line).matches()) {
                signed.append(
                        storage.signDownload(prefix + line, settings.segmentSignature())
                                .toASCIIString());
            } else {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "播放列表内容无效");
            }
            signed.append('\n');
        }
        return ResponseEntity.ok()
                .contentType(HLS)
                .cacheControl(CacheControl.noStore())
                .body(signed.toString());
    }

    private String requireHls(long videoId, Principal principal) {
        var video = videos.readable(videoId, AccountIdentity.userId(principal));
        if (video.hlsPrefix() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "视频尚未完成转码");
        }
        return video.hlsPrefix();
    }

    record Playback(String playlistUrl, Instant expiresAt) {}
}
