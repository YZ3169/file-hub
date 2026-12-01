package com.yuzhuo.filehub.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("rag_outbox_event")
public class RagOutboxEvent {

    public static final String TYPE_BINDING_UPSERT = "BINDING_UPSERT";
    public static final String TYPE_BINDING_REMOVE = "BINDING_REMOVE";
    public static final String TYPE_KB_DELETED = "KB_DELETED";

    public static final String DELIVERY_PENDING = "PENDING";
    public static final String DELIVERY_SENT = "SENT";
    public static final String DELIVERY_FAILED = "FAILED";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String eventType;

    private String kbId;

    private String fileId;

    private String fileHash;

    private String payload;

    private String deliveryStatus;

    private Integer retryCount;

    private LocalDateTime nextRetryAt;

    private LocalDateTime createdAt;

    private LocalDateTime sentAt;
}
