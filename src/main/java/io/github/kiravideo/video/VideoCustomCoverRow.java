package io.github.kiravideo.video;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("video_custom_covers")
final class VideoCustomCoverRow {

    @TableId(type = IdType.INPUT)
    Long videoId;

    byte[] jpeg;
}
