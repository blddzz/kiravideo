package io.github.kiravideo.media;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("media_artifacts")
class MediaArtifactRow {
    // The schema's unique cleanup key is used for deletion. The database still owns the composite
    // execution key.
    @TableId(type = IdType.INPUT)
    String objectPrefix;

    Long taskId;
    Long executionId;
    Long videoId;
}
