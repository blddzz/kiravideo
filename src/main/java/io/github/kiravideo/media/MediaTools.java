package io.github.kiravideo.media;

import io.github.kiravideo.task.PermanentTaskFailure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@Component
@Profile("worker")
@EnableConfigurationProperties(MediaSettings.class)
public class MediaTools {

    private static final Logger log = LoggerFactory.getLogger(MediaTools.class);

    private final MediaSettings settings;
    private final MediaLimits limits;
    private final JsonMapper json;

    MediaTools(MediaSettings settings, MediaLimits limits, JsonMapper json) {
        this.settings = settings;
        this.limits = limits;
        this.json = json;
    }

    MediaInfo inspect(Path source) throws IOException, InterruptedException, PermanentTaskFailure {
        String output;
        try {
            output =
                    run(
                            List.of(
                                    settings.ffprobe(),
                                    "-v",
                                    "error",
                                    "-of",
                                    "json",
                                    "-show_entries",
                                    "format=format_name,duration:format_tags=major_brand:stream=codec_type,width,height:stream_disposition=attached_pic:stream_side_data=rotation",
                                    source.toString()),
                            Duration.ofSeconds(30),
                            false);
        } catch (ToolExit error) {
            throw new PermanentTaskFailure("INVALID_VIDEO_FORMAT");
        }
        JsonNode probe = json.readTree(output);
        JsonNode format = probe.path("format");
        String container = format.path("format_name").asString("");
        double duration = format.path("duration").asDouble(Double.NaN);
        int height = 0;
        boolean audio = false;
        for (var stream : probe.path("streams")) {
            String type = stream.path("codec_type").asString("");
            if ("video".equals(type)
                    && height == 0
                    && stream.path("disposition").path("attached_pic").asInt() == 0) {
                height = stream.path("height").asInt();
                for (var sideData : stream.path("side_data_list")) {
                    if (Math.abs(sideData.path("rotation").asInt()) % 180 == 90) {
                        height = stream.path("width").asInt();
                        break;
                    }
                }
            }
            audio |= "audio".equals(type);
        }
        if (!List.of(container.split(",")).contains("mp4")
                || format.path("tags").path("major_brand").asString("").trim().equals("qt")
                || height < 4
                || !Double.isFinite(duration)
                || duration <= 0) {
            throw new PermanentTaskFailure("INVALID_VIDEO_FORMAT");
        }
        if (duration * 1_000 > limits.maxDuration().toMillis()) {
            throw new PermanentTaskFailure("VIDEO_DURATION_LIMIT");
        }
        return new MediaInfo(height, audio);
    }

    public boolean extractAudio(Path source, Path audio)
            throws IOException, InterruptedException, PermanentTaskFailure {
        if (!inspect(source).audio()) {
            return false;
        }
        run(
                List.of(
                        settings.ffmpeg(),
                        "-nostdin",
                        "-hide_banner",
                        "-v",
                        "error",
                        "-progress",
                        "pipe:1",
                        "-y",
                        "-copyts",
                        "-start_at_zero",
                        "-i",
                        source.toString(),
                        "-map",
                        "0:a:0",
                        "-vn",
                        "-af",
                        "aresample=16000:async=1:first_pts=0",
                        "-ac",
                        "1",
                        "-c:a",
                        "libmp3lame",
                        "-b:a",
                        "64k",
                        audio.toString()),
                settings.transcodeTimeout(),
                true);
        return true;
    }

    String resolution(Path segment) throws IOException, InterruptedException {
        String output =
                run(
                        List.of(
                                settings.ffprobe(),
                                "-v",
                                "error",
                                "-of",
                                "json",
                                "-select_streams",
                                "V:0",
                                "-show_entries",
                                "stream=width,height",
                                segment.toString()),
                        Duration.ofSeconds(30),
                        false);
        var video = json.readTree(output).path("streams").path(0);
        int width = video.path("width").asInt();
        int height = video.path("height").asInt();
        if (width <= 0 || height <= 0) {
            throw new IOException("HLS video resolution is missing");
        }
        return width + "x" + height;
    }

    void cover(Path segment, Path output) throws IOException, InterruptedException {
        run(
                List.of(
                        settings.ffmpeg(),
                        "-nostdin",
                        "-hide_banner",
                        "-v",
                        "error",
                        "-y",
                        "-i",
                        segment.toString(),
                        "-map",
                        "0:V:0",
                        "-frames:v",
                        "1",
                        "-vf",
                        "thumbnail=12,scale=640:360:force_original_aspect_ratio=decrease,pad=640:360:(ow-iw)/2:(oh-ih)/2,setsar=1",
                        "-c:v",
                        "mjpeg",
                        "-q:v",
                        "3",
                        "-update",
                        "1",
                        output.toString()),
                Duration.ofSeconds(30),
                false);
        if (Files.size(output) == 0) {
            throw new IOException("Video cover is empty");
        }
    }

    void encode(
            Path source,
            Path output,
            String variant,
            int height,
            String rate,
            String peak,
            String buffer)
            throws IOException, InterruptedException {
        run(
                List.of(
                        settings.ffmpeg(),
                        "-nostdin",
                        "-hide_banner",
                        "-v",
                        "error",
                        "-progress",
                        "pipe:1",
                        "-y",
                        "-i",
                        source.toString(),
                        "-map",
                        "0:V:0",
                        "-map",
                        "0:a:0?",
                        "-vf",
                        "scale=-2:" + height,
                        "-c:v",
                        "libx264",
                        "-preset",
                        "fast",
                        "-pix_fmt",
                        "yuv420p",
                        "-b:v",
                        rate,
                        "-maxrate",
                        peak,
                        "-bufsize",
                        buffer,
                        "-sc_threshold",
                        "0",
                        "-force_key_frames",
                        "expr:gte(t,n_forced*4)",
                        "-c:a",
                        "aac",
                        "-b:a",
                        "96k",
                        "-ac",
                        "2",
                        "-f",
                        "hls",
                        "-hls_time",
                        "4",
                        "-hls_playlist_type",
                        "vod",
                        "-hls_flags",
                        "independent_segments",
                        "-hls_segment_filename",
                        output.resolve(variant + "-%05d.ts").toString(),
                        output.resolve(variant + ".m3u8").toString()),
                settings.transcodeTimeout(),
                true);
    }

    private String run(List<String> command, Duration timeout, boolean progress)
            throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new StringBuilder();
        var readError = new AtomicReference<IOException>();
        Thread reader =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    try (var lines =
                                            new BufferedReader(
                                                    new InputStreamReader(
                                                            process.getInputStream(),
                                                            StandardCharsets.UTF_8))) {
                                        long nextLog = 0;
                                        for (String line = lines.readLine();
                                                line != null;
                                                line = lines.readLine()) {
                                            if (!progress
                                                    && output.length() + line.length()
                                                            < 64 * 1024) {
                                                output.append(line).append('\n');
                                            }
                                            if (progress && line.startsWith("out_time_us=")) {
                                                String time =
                                                        line.substring("out_time_us=".length());
                                                if (time.matches("[0-9]{1,16}")
                                                        && Long.parseLong(time) >= nextLog) {
                                                    log.debug("FFmpeg output position {} µs", time);
                                                    nextLog = Long.parseLong(time) + 30_000_000;
                                                }
                                            }
                                        }
                                    } catch (IOException error) {
                                        readError.set(error);
                                    }
                                });
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IOException("Media command timed out");
            }
            if (!reader.join(Duration.ofSeconds(5))) {
                throw new IOException("Media command output did not close");
            }
            if (readError.get() != null) {
                throw readError.get();
            }
            if (process.exitValue() != 0) {
                throw new ToolExit(process.exitValue());
            }
            return output.toString();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    record MediaInfo(int height, boolean audio) {}

    private static final class ToolExit extends IOException {
        ToolExit(int code) {
            super("Media command exited with code " + code);
        }
    }
}
