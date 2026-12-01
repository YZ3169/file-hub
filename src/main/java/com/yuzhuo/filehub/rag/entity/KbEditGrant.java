package com.yuzhuo.filehub.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("kb_edit_grant")
public class KbEditGrant {

    public static final String INIT_REQUESTER = "REQUESTER";
    public static final String INIT_OWNER = "OWNER";

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_REVOKED = "REVOKED";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String kbId;

    private String fileId;

    private Long ownerId;

    private Long granteeUserId;

    private String initiatedBy;

    private String status;

    private String reason;

    private LocalDateTime expiresAt;

    private Long decidedBy;

    private LocalDateTime decidedAt;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
