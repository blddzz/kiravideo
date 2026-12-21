package io.github.kiravideo.ai;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("video_subtitle_index_attempts")
class SubtitleIndexAttemptRow {
    @TableId(type = IdType.INPUT)
    String version;

    Long videoId;
    Long trackId;
    Long taskId;
    Long executionId;
}
