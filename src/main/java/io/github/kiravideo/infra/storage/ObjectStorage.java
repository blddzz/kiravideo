package io.github.kiravideo.infra.storage;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface ObjectStorage {

    String startUpload(String key, String contentType, Map<String, String> metadata);

    URI signPart(String key, String uploadId, int partNumber, Duration validity);

    List<Part> parts(String key, String uploadId);

    void completeUpload(String key, String uploadId, List<Part> parts);

    void abortUpload(String key, String uploadId);

    List<String> pendingUploads(String key);

    Optional<ObjectInfo> stat(String key);

    InputStream open(String key);

    void put(String key, String contentType, Path file);

    void delete(String key);

    List<String> keys(String prefix);

    URI signDownload(String key, Duration validity);

    record Part(int partNumber, long size, String etag) {}

    record ObjectInfo(long size, Map<String, String> metadata) {}
}
