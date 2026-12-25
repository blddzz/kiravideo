package io.github.kiravideo.video;

import io.github.kiravideo.infra.database.PrimaryReads;
import io.github.kiravideo.infra.storage.ObjectStorage;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Locale;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

@Service
@Profile("!worker")
class VideoCovers {

    private static final int WIDTH = 640;
    private static final int HEIGHT = 360;
    private static final int MAX_BYTES = 2 * 1024 * 1024;

    private final VideoQueryService queries;
    private final VideoReadQueries readQueries;
    private final VideoCustomCoverMapper covers;
    private final ObjectStorage storage;
    private final PrimaryReads reads;

    VideoCovers(
            VideoQueryService queries,
            VideoReadQueries readQueries,
            VideoCustomCoverMapper covers,
            ObjectStorage storage,
            PrimaryReads reads) {
        this.queries = queries;
        this.readQueries = readQueries;
        this.covers = covers;
        this.storage = storage;
        this.reads = reads;
    }

    byte[] read(long id, Long viewerId) {
        var video = queries.readable(id, viewerId);
        if (video.cached()) {
            if (video.hasCustomCover()) {
                return reads.read("cover", () -> readQueries.publishedCustomCover(id))
                        .orElseThrow(VideoAccess::notFound);
            }
            return readGeneratedCover(video.generatedCoverReady(), video.hlsPrefix());
        }
        var custom = reads.read("cover", () -> covers.selectById(id));
        if (custom != null) {
            return custom.jpeg;
        }
        return readGeneratedCover(video.generatedCoverReady(), video.hlsPrefix());
    }

    private byte[] readGeneratedCover(boolean generatedCoverReady, String hlsPrefix) {
        if (!generatedCoverReady || hlsPrefix == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "封面尚未生成");
        }
        try (var input = storage.open(hlsPrefix + "cover.jpg")) {
            byte[] jpeg = input.readNBytes(MAX_BYTES + 1);
            if (jpeg.length == 0 || jpeg.length > MAX_BYTES) {
                throw new IOException("Invalid generated cover size");
            }
            return jpeg;
        } catch (IOException | RuntimeException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法读取封面");
        }
    }

    static byte[] normalize(MultipartFile upload) {
        if (upload.getSize() > MAX_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "封面最多 2 MiB");
        }
        try (var raw = upload.getInputStream();
                var input = new MemoryCacheImageInputStream(raw)) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw invalidCover();
            }
            var reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!format.equals("jpeg") && !format.equals("png")) {
                    throw invalidCover();
                }
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > 4096 || height > 4096) {
                    throw invalidCover();
                }
                var options = reader.getDefaultReadParam();
                int sample = Math.max(1, Math.min(width / WIDTH, height / HEIGHT));
                options.setSourceSubsampling(sample, sample, 0, 0);
                return jpeg(reader.read(0, options));
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException error) {
            throw invalidCover();
        }
    }

    private static byte[] jpeg(BufferedImage original) throws IOException {
        var output = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        double scale =
                Math.max(
                        (double) WIDTH / original.getWidth(),
                        (double) HEIGHT / original.getHeight());
        int width = (int) Math.ceil(original.getWidth() * scale);
        int height = (int) Math.ceil(original.getHeight() * scale);
        var painter = output.createGraphics();
        try {
            painter.setColor(Color.BLACK);
            painter.fillRect(0, 0, WIDTH, HEIGHT);
            painter.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            painter.drawImage(
                    original, (WIDTH - width) / 2, (HEIGHT - height) / 2, width, height, null);
        } finally {
            painter.dispose();
        }
        var bytes = new ByteArrayOutputStream();
        if (!ImageIO.write(output, "jpeg", bytes)) {
            throw new IOException("JPEG encoder not available");
        }
        return bytes.toByteArray();
    }

    private static ResponseStatusException invalidCover() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择有效的 JPG 或 PNG，宽高最多 4096 像素");
    }
}
