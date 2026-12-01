package com.yuzhuo.filehub.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("kb_space")
public class KbSpace {

    public static final String TYPE_PERSONAL = "PERSONAL";
    public static final String TYPE_TEAM = "TEAM";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String kbId;

    private String name;

    private String description;

    private String spaceType;

    private Long ownerId;

    private String autoFolders;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
