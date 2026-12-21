package io.github.kiravideo.ai;

import java.util.List;

record AiSummary(String summary, List<Chapter> chapters) {

    record Chapter(String title, long startMs) {}
}
