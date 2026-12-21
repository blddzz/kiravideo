package io.github.kiravideo.ai;

import io.github.kiravideo.account.AccountIdentity;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

@RestController
@Profile("!worker")
@RequestMapping("/api/videos/{id}")
class VideoAiController {

    private final VideoAiService ai;

    VideoAiController(VideoAiService ai) {
        this.ai = ai;
    }

    @GetMapping("/subtitles")
    VideoAiService.Subtitles subtitles(@PathVariable long id, Principal principal) {
        return ai.subtitles(id, AccountIdentity.userId(principal));
    }

    @GetMapping("/ai")
    VideoAiService.Summary summary(@PathVariable long id, Principal principal) {
        return ai.summary(id, AccountIdentity.userId(principal));
    }

    @PostMapping("/questions")
    VideoAiService.Answer question(
            @PathVariable long id, Principal principal, @Valid @RequestBody Question input) {
        return ai.question(id, AccountIdentity.requireUserId(principal), input.question().strip());
    }

    record Question(@NotBlank @Size(max = 1_000) String question) {}
}
