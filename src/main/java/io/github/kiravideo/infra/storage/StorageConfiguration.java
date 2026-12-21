package io.github.kiravideo.infra.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(StorageConfiguration.Settings.class)
class StorageConfiguration {

    @Bean
    S3Client storageClient(Settings settings) {
        return S3Client.builder()
                .endpointOverride(settings.endpoint())
                .region(Region.US_EAST_1)
                .credentialsProvider(credentials(settings))
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(
                        UrlConnectionHttpClient.builder()
                                .connectionTimeout(Duration.ofSeconds(5))
                                .socketTimeout(Duration.ofSeconds(30)))
                .overrideConfiguration(options -> options.apiCallTimeout(Duration.ofMinutes(1)))
                .build();
    }

    @Bean
    S3Presigner storagePresigner(Settings settings) {
        return S3Presigner.builder()
                .endpointOverride(settings.publicEndpoint())
                .region(Region.US_EAST_1)
                .credentialsProvider(credentials(settings))
                .serviceConfiguration(
                        S3Configuration.builder()
                                .pathStyleAccessEnabled(true)
                                .checksumValidationEnabled(false)
                                .build())
                .build();
    }

    @Bean
    ObjectStorage objectStorage(
            S3Client storageClient, S3Presigner storagePresigner, Settings settings) {
        return new MinioStorage(storageClient, storagePresigner, settings.bucket());
    }

    private StaticCredentialsProvider credentials(Settings settings) {
        return StaticCredentialsProvider.create(
                AwsBasicCredentials.create(settings.accessKey(), settings.secretKey()));
    }

    @ConfigurationProperties("kiravideo.storage")
    record Settings(
            URI endpoint, URI publicEndpoint, String accessKey, String secretKey, String bucket) {
        @Override
        public String toString() {
            return "StorageSettings[bucket=" + bucket + "]";
        }
    }
}
