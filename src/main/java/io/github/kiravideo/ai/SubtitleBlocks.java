package io.github.kiravideo.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

final class SubtitleBlocks {

    private static final int BLOCK_SIZE = 4;
    private static final int OVERLAP = 1;

    private SubtitleBlocks() {}

    static List<Block> merge(List<SubtitleSegment> segments) {
        var blocks = new ArrayList<Block>();
        for (int start = 0; start < segments.size(); start += BLOCK_SIZE - OVERLAP) {
            int end = Math.min(start + BLOCK_SIZE, segments.size());
            var range = segments.subList(start, end);
            blocks.add(
                    new Block(
                            range.stream()
                                    .map(SubtitleSegment::text)
                                    .collect(Collectors.joining("\n")),
                            range.stream().map(SubtitleSegment::id).toList()));
            if (end == segments.size()) {
                break;
            }
        }
        return List.copyOf(blocks);
    }

    record Block(String text, List<Long> segmentIds) {}
}
