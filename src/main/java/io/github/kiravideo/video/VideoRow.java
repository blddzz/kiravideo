package io.github.kiravideo.video;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("videos")
public final class VideoRow {

    @TableId(type = IdType.AUTO)
    Long id;

    Long authorId;
    String title;
    String description;
    String status;
    LocalDateTime deletedAt;
    Long sourceUploadId;
    String sourceObjectKey;
    String hlsPrefix;
    boolean generatedCoverReady;
    Long currentSubtitleTrackId;
    String subtitleState;
    LocalDateTime createdAt;
    LocalDateTime updatedAt;

    public long id() {
        return id;
    }

    public long authorId() {
        return authorId;
    }

    public String title() {
        return title;
    }

    public String description() {
        return description;
    }

    public String status() {
        return status;
    }

    boolean published() {
        return "PUBLISHED".equals(status);
    }

    public LocalDateTime deletedAt() {
        return deletedAt;
    }

    public Long sourceUploadId() {
        return sourceUploadId;
    }

    public String sourceObjectKey() {
        return sourceObjectKey;
    }

    public String hlsPrefix() {
        return hlsPrefix;
    }

    public boolean generatedCoverReady() {
        return generatedCoverReady;
    }

    public Long currentSubtitleTrackId() {
        return currentSubtitleTrackId;
    }

    public String subtitleState() {
        return subtitleState;
    }

    public LocalDateTime updatedAt() {
        return updatedAt;
    }
}
