package io.github.kiravideo.infra.storage;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

final class MinioStorage implements ObjectStorage {

    private final S3Client client;
    private final S3Presigner presigner;
    private final String bucket;
    private boolean bucketChecked;

    MinioStorage(S3Client client, S3Presigner presigner, String bucket) {
        this.client = client;
        this.presigner = presigner;
        this.bucket = bucket;
    }

    @Override
    public String startUpload(String key, String contentType, Map<String, String> metadata) {
        ensureBucket();
        return client.createMultipartUpload(
                        request ->
                                request.bucket(bucket)
                                        .key(key)
                                        .contentType(contentType)
                                        .metadata(metadata))
                .uploadId();
    }

    @Override
    public URI signPart(String key, String uploadId, int partNumber, Duration validity) {
        var signed =
                presigner.presignUploadPart(
                        request ->
                                request.signatureDuration(validity)
                                        .uploadPartRequest(
                                                part ->
                                                        part.bucket(bucket)
                                                                .key(key)
                                                                .uploadId(uploadId)
                                                                .partNumber(partNumber)));
        return URI.create(signed.url().toExternalForm());
    }

    @Override
    public List<Part> parts(String key, String uploadId) {
        return client
                .listPartsPaginator(request -> request.bucket(bucket).key(key).uploadId(uploadId))
                .parts()
                .stream()
                .map(part -> new Part(part.partNumber(), part.size(), part.eTag()))
                .toList();
    }

    @Override
    public void completeUpload(String key, String uploadId, List<Part> parts) {
        var manifest =
                parts.stream()
                        .map(
                                part ->
                                        CompletedPart.builder()
                                                .partNumber(part.partNumber())
                                                .eTag(part.etag())
                                                .build())
                        .toList();
        client.completeMultipartUpload(
                request ->
                        request.bucket(bucket)
                                .key(key)
                                .uploadId(uploadId)
                                .multipartUpload(upload -> upload.parts(manifest)));
    }

    @Override
    public void abortUpload(String key, String uploadId) {
        try {
            client.abortMultipartUpload(
                    request -> request.bucket(bucket).key(key).uploadId(uploadId));
        } catch (S3Exception exception) {
            if (exception.statusCode() != 404) {
                throw exception;
            }
        }
    }

    @Override
    public List<String> pendingUploads(String key) {
        try {
            return client
                    .listMultipartUploadsPaginator(request -> request.bucket(bucket).prefix(key))
                    .uploads()
                    .stream()
                    .filter(upload -> key.equals(upload.key()))
                    .map(upload -> upload.uploadId())
                    .toList();
        } catch (S3Exception exception) {
            if (exception.statusCode() == 404) {
                return List.of();
            }
            throw exception;
        }
    }

    @Override
    public Optional<ObjectInfo> stat(String key) {
        try {
            var object = client.headObject(request -> request.bucket(bucket).key(key));
            var metadata =
                    object.metadata().entrySet().stream()
                            .collect(
                                    Collectors.toUnmodifiableMap(
                                            entry -> entry.getKey().toLowerCase(Locale.ROOT),
                                            Map.Entry::getValue,
                                            (first, last) -> last));
            return Optional.of(new ObjectInfo(object.contentLength(), metadata));
        } catch (S3Exception exception) {
            if (exception.statusCode() == 404) {
                return Optional.empty();
            }
            throw exception;
        }
    }

    @Override
    public InputStream open(String key) {
        return client.getObject(request -> request.bucket(bucket).key(key));
    }

    @Override
    public void put(String key, String contentType, Path file) {
        ensureBucket();
        client.putObject(
                request -> request.bucket(bucket).key(key).contentType(contentType),
                RequestBody.fromFile(file));
    }

    @Override
    public void delete(String key) {
        try {
            client.deleteObject(request -> request.bucket(bucket).key(key));
        } catch (S3Exception exception) {
            if (exception.statusCode() != 404) {
                throw exception;
            }
        }
    }

    @Override
    public List<String> keys(String prefix) {
        try {
            return client
                    .listObjectsV2Paginator(request -> request.bucket(bucket).prefix(prefix))
                    .contents()
                    .stream()
                    .map(object -> object.key())
                    .toList();
        } catch (S3Exception exception) {
            if (exception.statusCode() == 404) {
                return List.of();
            }
            throw exception;
        }
    }

    @Override
    public URI signDownload(String key, Duration validity) {
        var signed =
                presigner.presignGetObject(
                        request ->
                                request.signatureDuration(validity)
                                        .getObjectRequest(
                                                object -> object.bucket(bucket).key(key)));
        return URI.create(signed.url().toExternalForm());
    }

    private synchronized void ensureBucket() {
        if (bucketChecked) {
            return;
        }
        try {
            client.headBucket(request -> request.bucket(bucket));
        } catch (S3Exception exception) {
            if (exception.statusCode() != 404) {
                throw exception;
            }
            try {
                client.createBucket(request -> request.bucket(bucket));
            } catch (BucketAlreadyOwnedByYouException alreadyCreated) {
                // The other application process created the private bucket.
            }
        }
        bucketChecked = true;
    }
}
