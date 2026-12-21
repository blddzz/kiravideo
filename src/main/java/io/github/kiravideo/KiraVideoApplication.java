package io.github.kiravideo;

import io.github.kiravideo.media.MediaLimits;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(MediaLimits.class)
public class KiraVideoApplication {

    public static void main(String[] args) {
        SpringApplication.run(KiraVideoApplication.class, args);
    }
}
