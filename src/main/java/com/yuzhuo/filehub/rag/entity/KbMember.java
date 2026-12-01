package com.yuzhuo.filehub.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("kb_member")
public class KbMember {

    public static final String ROLE_ADMIN = "ADMIN";
    public static final String ROLE_EDITOR = "EDITOR";
    public static final String ROLE_VIEWER = "VIEWER";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String kbId;

    private Long userId;

    private String role;

    private LocalDateTime createTime;

    public static int rankOf(String role) {
        if (ROLE_ADMIN.equals(role)) {
            return 3;
        }
        if (ROLE_EDITOR.equals(role)) {
            return 2;
        }
        if (ROLE_VIEWER.equals(role)) {
            return 1;
        }
        return 0;
    }
}
