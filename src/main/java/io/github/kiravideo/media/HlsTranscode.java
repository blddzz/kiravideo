package io.github.kiravideo.media;

import io.github.kiravideo.infra.storage.ObjectStorage;
import io.github.kiravideo.task.PermanentTaskFailure;
import io.github.kiravideo.task.TaskExecution;
import io.github.kiravideo.task.TaskHandler;
import io.github.kiravideo.task.TaskResult;
import io.github.kiravideo.task.TaskType;
import io.github.kiravideo.video.VideoArtifactReferences;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Component
@Profile("worker")
class HlsTranscode implements TaskHandler {

    private static final Logger log = LoggerFactory.getLogger(HlsTranscode.class);
    private static final String MASTER_HEADER =
            """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-INDEPENDENT-SEGMENTS
            """;

    private final ObjectStorage storage;
    private final MediaTools tools;
    private final MediaArtifacts artifacts;
    private final VideoArtifactReferences references;
    private final HlsOutputUpload upload;
    private final MeterRegistry meters;

    HlsTranscode(
            ObjectStorage storage,
            MediaTools tools,
            MediaArtifacts artifacts,
            VideoArtifactReferences references,
            HlsOutputUpload upload,
            MeterRegistry meters) {
        this.storage = storage;
        this.tools = tools;
        this.artifacts = artifacts;
        this.references = references;
        this.upload = upload;
        this.meters = meters;
    }

    @Override
    public TaskType type() {
        return TaskType.TRANSCODE;
    }

    @Override
    public TaskResult execute(TaskExecution execution) throws Exception {
        String sourceKey =
                references
                        .sourceKey(execution.videoId(), execution.inputVersion())
                        .orElseThrow(() -> new PermanentTaskFailure("SOURCE_UNAVAILABLE"));
        Path scratch = Files.createTempDirectory("kiravideo-hls-");
        String prefix =
                "hls/"
                        + execution.videoId()
                        + "/"
                        + execution.taskId()
                        + "/"
                        + execution.executionId()
                        + "/";
        try {
            Path source = scratch.resolve("source.mp4");
            var downloadTime = Timer.start(meters);
            try (var input = storage.open(sourceKey)) {
                Files.copy(input, source);
            }
            downloadTime.stop(
                    meters.timer(
                            "kiravideo.media.transcode.stage",
                            "stage",
                            "download",
                            "rendition",
                            "all"));
            var info = tools.inspect(source);
            Path hls = Files.createDirectory(scratch.resolve("hls"));
            StringBuilder master = new StringBuilder(MASTER_HEADER);
            Path firstLowSegment = null;
            for (Variant variant : variants(info.height())) {
                var encodeTime = Timer.start(meters);
                tools.encode(
                        source,
                        hls,
                        variant.name(),
                        variant.height(),
                        variant.rate(),
                        variant.peak(),
                        variant.buffer());
                encodeTime.stop(
                        meters.timer(
                                "kiravideo.media.transcode.stage",
                                "stage",
                                "encode",
                                "rendition",
                                variant.name()));
                Path firstSegment = verifyVariant(hls, variant.name());
                master.append("#EXT-X-STREAM-INF:BANDWIDTH=")
                        .append(variant.bandwidth())
                        .append(",RESOLUTION=")
                        .append(tools.resolution(firstSegment))
                        .append('\n')
                        .append(variant.name())
                        .append(".m3u8\n");
                if (variant.name().equals("low")) {
                    firstLowSegment = firstSegment;
                }
            }
            Files.writeString(hls.resolve("master.m3u8"), master);
            Path cover = scratch.resolve("cover.jpg");
            boolean hasCover = generateCover(firstLowSegment, cover);
            var outputs = new ArrayList<Path>();
            try (var files = Files.list(hls)) {
                files.forEach(outputs::add);
            }
            if (hasCover) {
                outputs.add(cover);
            }
            artifacts.track(execution, prefix);
            var uploadTime = Timer.start(meters);
            upload.write(execution, prefix, outputs);
            uploadTime.stop(
                    meters.timer(
                            "kiravideo.media.transcode.stage",
                            "stage",
                            "upload",
                            "rendition",
                            "all"));
            return TaskResult.withReference(
                    prefix,
                    () ->
                            references.publishHls(
                                    execution.videoId(),
                                    execution.inputVersion(),
                                    prefix,
                                    hasCover));
        } finally {
            removeScratch(scratch);
        }
    }

    private static List<Variant> variants(int sourceHeight) {
        int high = Math.min(1080, sourceHeight / 2 * 2);
        int low = high > 360 ? 360 : high / 4 * 2;
        var variants = new ArrayList<Variant>();
        if (high > 720) {
            variants.add(new Variant("high", high, "4500k", "5200k", "7800k", 5_600_000));
            variants.add(new Variant("mid", 720, "2300k", "2900k", "4600k", 3_200_000));
        } else {
            variants.add(new Variant("high", high, "2300k", "2900k", "4600k", 3_200_000));
        }
        variants.add(new Variant("low", low, "650k", "950k", "1300k", 1_150_000));
        return variants;
    }

    private record Variant(
            String name, int height, String rate, String peak, String buffer, int bandwidth) {}

    private boolean generateCover(Path segment, Path cover) throws InterruptedException {
        try {
            tools.cover(segment, cover);
            return true;
        } catch (IOException error) {
            log.warn(
                    "Could not generate video cover, error type {}",
                    error.getClass().getSimpleName());
            return false;
        }
    }

    private Path verifyVariant(Path dir, String variant) throws IOException {
        var lines = Files.readAllLines(dir.resolve(variant + ".m3u8"));
        var segments =
                lines.stream().filter(line -> !line.isBlank() && !line.startsWith("#")).toList();
        if (!lines.contains("#EXT-X-ENDLIST") || segments.isEmpty()) {
            throw new IOException("HLS variant is incomplete");
        }
        for (String name : segments) {
            if (!name.matches(variant + "-[0-9]{5,}\\.ts") || Files.size(dir.resolve(name)) == 0) {
                throw new IOException("HLS variant has an invalid segment");
            }
        }
        return dir.resolve(segments.getFirst());
    }

    private void removeScratch(Path scratch) {
        try (var paths = Files.walk(scratch)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException error) {
            log.warn(
                    "Could not remove transcode scratch files, error type {}",
                    error.getClass().getSimpleName());
        }
    }
}
