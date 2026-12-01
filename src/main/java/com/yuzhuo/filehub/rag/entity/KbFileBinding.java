package com.yuzhuo.filehub.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("kb_file_binding")
public class KbFileBinding {

    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_AUTO_FOLDER = "AUTO_FOLDER";

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_INDEXING = "INDEXING";
    public static final String STATUS_FTS_ONLY = "FTS_ONLY";
    public static final String STATUS_READY = "READY";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_SKIPPED = "SKIPPED";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String kbId;

    private String fileId;

    private String fileHash;

    private String fileName;

    private String relativePath;

    private Long ownerId;

    private String bindSource;

    private String indexStatus;

    private Integer chunkCount;

    private String errorMessage;

    private Integer active;

    private LocalDateTime indexedAt;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
