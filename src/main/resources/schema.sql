-- file-hub 建表脚本
-- 用法：mysql -uroot -p < schema.sql
-- 设计说明见 README「表结构为什么长这样」

CREATE DATABASE IF NOT EXISTS `file_hub`
    DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;

USE `file_hub`;

-- ---------------------------------------------------------------------------
-- 用户与会话
-- ---------------------------------------------------------------------------

DROP TABLE IF EXISTS `user_account`;
CREATE TABLE `user_account`
(
    `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `username`      VARCHAR(32)  NOT NULL COMMENT '登录名（唯一，大小写不敏感）',
    `password_hash` VARCHAR(100) NOT NULL COMMENT 'BCrypt 密码摘要，绝不存明文',
    `role`                VARCHAR(16)  NOT NULL DEFAULT 'USER' COMMENT 'USER / ADMIN',
    `enabled`             TINYINT      NOT NULL DEFAULT 1 COMMENT '1=可登录',
    `storage_quota_bytes` BIGINT       NOT NULL DEFAULT -1 COMMENT '存储配额（字节），-1 表示不限制',
    `created_at`          DATETIME     NOT NULL,
    `updated_at`    DATETIME     NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_username` (`username`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='用户表';

DROP TABLE IF EXISTS `user_session`;
CREATE TABLE `user_session`
(
    `id`           BIGINT      NOT NULL AUTO_INCREMENT,
    `user_id`      BIGINT      NOT NULL,
    `token_hash`   CHAR(64)    NOT NULL COMMENT '随机 Token 的 SHA-256；数据库泄漏也拿不到原 Token',
    `expires_at`   DATETIME    NOT NULL,
    `created_at`   DATETIME    NOT NULL,
    `last_used_at` DATETIME             DEFAULT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_token_hash` (`token_hash`),
    KEY `idx_session_user` (`user_id`),
    KEY `idx_session_expires` (`expires_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='登录会话（不透明 Bearer Token）';

DROP TABLE IF EXISTS `download_ticket`;
CREATE TABLE `download_ticket`
(
    `id`          BIGINT      NOT NULL AUTO_INCREMENT,
    `ticket_hash` CHAR(64)    NOT NULL,
    `file_id`     VARCHAR(64) NOT NULL,
    `user_id`     BIGINT      NOT NULL,
    `share_id`    BIGINT               DEFAULT NULL COMMENT '关联分享 ID（取消或重置提取码时立即吊销）',
    `share_version` INT                DEFAULT NULL COMMENT '签发时的分享授权版本；普通下载票据为 NULL',
    `kb_id`       VARCHAR(64)          DEFAULT NULL COMMENT '关联知识库 ID；普通/分享票据为 NULL',
    `expires_at`  DATETIME    NOT NULL,
    `created_at`  DATETIME    NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_ticket_hash` (`ticket_hash`),
    KEY `idx_ticket_expires` (`expires_at`),
    KEY `idx_ticket_share` (`share_id`),
    KEY `idx_ticket_kb` (`kb_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='浏览器下载用短期票据';

-- 文件主表。一行 = 一个逻辑文件（同一个物理文件被秒传命中时会有多行共享 storage_path）
DROP TABLE IF EXISTS `file_info`;
CREATE TABLE `file_info`
(
    `id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `file_id`      VARCHAR(64)  NOT NULL COMMENT '对外暴露的文件标识（UUID，不暴露自增 ID）',
    `file_name`    VARCHAR(255) NOT NULL COMMENT '原始文件名（含扩展名）',
    `relative_path` VARCHAR(4096) NOT NULL DEFAULT '' COMMENT '文件夹上传的相对路径（含文件名），普通文件为空',
    `file_size`    BIGINT       NOT NULL COMMENT '文件总字节数',
    `file_hash`    CHAR(64)     NOT NULL COMMENT '全文件 SHA-256（hex，小写），秒传与完整性校验都靠它',
    `chunk_size`   INT          NOT NULL COMMENT '该次上传约定的分片大小',
    `chunk_total`  INT          NOT NULL COMMENT '分片总数',
    `storage_path` VARCHAR(500)          DEFAULT NULL COMMENT '成品在存储后端中的相对路径；上传中为 NULL',
    `status`       TINYINT      NOT NULL DEFAULT 0 COMMENT '0=上传中 1=已完成 2=回收站',
    `owner_id`     BIGINT                DEFAULT NULL COMMENT '所属用户；旧数据为 NULL，仅管理员可见',
    `deleted_at`   DATETIME              DEFAULT NULL COMMENT '移入回收站时间',
    `create_time`  DATETIME     NOT NULL COMMENT '创建时间',
    `update_time`  DATETIME     NOT NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_file_id` (`file_id`),
    -- 秒传的查询条件就是 (file_hash, file_size, status)，做成联合索引直接命中
    KEY `idx_hash_size_status` (`file_hash`, `file_size`, `status`),
    -- 删除时按 storage_path 数引用行数，秒传产生的多行会共享同一个物理文件
    KEY `idx_storage_path` (`storage_path`),
    -- 定时清理的查询条件就是 (status = 0, update_time < cutoff)
    KEY `idx_status_update` (`status`, `update_time`),
    -- 回收站过期清理
    KEY `idx_status_deleted` (`status`, `deleted_at`),
    -- 列表按状态过滤后按 id 倒序分页
    KEY `idx_status_id` (`status`, `id`),
    -- 用户列表：先按 owner 过滤，再按 status 过滤/排序
    KEY `idx_owner_status_id` (`owner_id`, `status`, `id`),
    -- 用户级秒传检查
    KEY `idx_owner_hash_size_status` (`owner_id`, `file_hash`, `file_size`, `status`),
    -- 中文文件名搜索：ngram 把 "测试报告" 切成二元组，比 LIKE '%关键词%' 全表扫描快得多。
    -- 需要 MySQL 8（内置 ngram 解析器），MySQL 5.7 没有这个 parser。
    FULLTEXT KEY `ft_file_name` (`file_name`) WITH PARSER ngram
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='文件主表';

-- 分片表。一行 = 一个已成功落盘的分片
DROP TABLE IF EXISTS `file_chunk`;
CREATE TABLE `file_chunk`
(
    `id`          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `file_id`     VARCHAR(64) NOT NULL COMMENT '所属文件标识',
    `chunk_index` INT         NOT NULL COMMENT '分片序号，从 0 开始',
    `chunk_size`  INT         NOT NULL COMMENT '该分片实际字节数（最后一片通常更小）',
    `chunk_hash`  CHAR(64)             DEFAULT NULL COMMENT '该分片的 SHA-256（hex 小写）；上传时校验、合并时逐片复算',
    `create_time` DATETIME    NOT NULL COMMENT '落盘时间',
    PRIMARY KEY (`id`),
    -- 关键：靠这个唯一索引把"重复上传同一分片"变成幂等操作（并发下第二次会撞唯一键而不是写坏数据）
    UNIQUE KEY `uk_file_chunk` (`file_id`, `chunk_index`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='文件分片表';

-- 分享表。一行 = 一个分享链接；提取码只存 BCrypt 摘要。
DROP TABLE IF EXISTS `file_share`;
CREATE TABLE `file_share`
(
    `id`              BIGINT      NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `share_token`     VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
        COMMENT '链接中的随机标识（43 字符）；只是定位符，不是口令。必须大小写敏感',
    `file_id`         VARCHAR(64) NOT NULL COMMENT '被分享文件',
    `owner_id`        BIGINT      NOT NULL COMMENT '创建者，也是匿名下载票据的签发主体',
    `code_hash`       VARCHAR(100) NOT NULL DEFAULT '' COMMENT '4 位提取码的 BCrypt 摘要，免码分享为空',
    `require_code`    TINYINT     NOT NULL DEFAULT 1 COMMENT '1=需要提取码 0=免提取码公开链接',
    `expires_at`      DATETIME             DEFAULT NULL COMMENT 'NULL=永久有效',
    `status`          TINYINT     NOT NULL DEFAULT 1 COMMENT '1=有效 0=已取消',
    `download_count`  BIGINT      NOT NULL DEFAULT 0 COMMENT '成功校验提取码的次数',
    `max_downloads`   BIGINT               DEFAULT NULL COMMENT '最大允许验证/下载次数，NULL=不限制',
    `failed_attempts` INT         NOT NULL DEFAULT 0 COMMENT '当前窗口内连续输错次数',
    `locked_until`    DATETIME             DEFAULT NULL COMMENT '锁定截止时间；NULL=未锁定',
    `auth_version`    INT         NOT NULL DEFAULT 0 COMMENT '授权版本；取消或重置提取码时递增',
    `create_time`     DATETIME    NOT NULL,
    `update_time`     DATETIME    NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_share_token` (`share_token`),
    KEY `idx_share_owner` (`owner_id`, `id`),
    KEY `idx_share_file` (`file_id`),
    KEY `idx_share_status_expires` (`status`, `expires_at`),
    KEY `idx_share_update_time` (`update_time`),
    KEY `idx_share_expires` (`expires_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='文件分享（链接 + 提取码）';

-- 显式文件夹（用于新建空文件夹、文件夹重命名/移动、空目录展示）
DROP TABLE IF EXISTS `file_folder`;
CREATE TABLE `file_folder`
(
    `id`               BIGINT        NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `owner_id`         BIGINT        NOT NULL COMMENT '所属用户',
    `folder_path`      VARCHAR(4096) NOT NULL COMMENT '相对目录路径（不含首尾斜杠），如 docs/2026',
    `folder_path_hash` CHAR(64)      NOT NULL COMMENT 'folder_path 的 SHA-256（大小写敏感唯一约束）',
    `create_time`      DATETIME      NOT NULL,
    `update_time`      DATETIME      NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_owner_folder_hash` (`owner_id`, `folder_path_hash`),
    KEY `idx_folder_owner` (`owner_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='显式文件夹记录';

-- 操作审计日志
DROP TABLE IF EXISTS `audit_log`;
CREATE TABLE `audit_log`
(
    `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `user_id`     BIGINT                DEFAULT NULL COMMENT '操作人 ID，匿名操作为 NULL',
    `username`    VARCHAR(64)           DEFAULT NULL COMMENT '操作人用户名',
    `action`      VARCHAR(64)  NOT NULL COMMENT '动作标识',
    `target_type` VARCHAR(32)           DEFAULT NULL COMMENT '对象类型',
    `target_id`   VARCHAR(128)          DEFAULT NULL COMMENT '对象标识',
    `detail`      VARCHAR(512)          DEFAULT NULL COMMENT '详情摘要',
    `client_ip`   VARCHAR(64)           DEFAULT NULL COMMENT '来源 IP',
    `created_at`  DATETIME     NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_audit_user_time` (`user_id`, `created_at`),
    KEY `idx_audit_created` (`created_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='操作审计日志';

-- 批量/文件夹打包下载短期票据
DROP TABLE IF EXISTS `zip_ticket`;
CREATE TABLE `zip_ticket`
(
    `id`          BIGINT       NOT NULL AUTO_INCREMENT,
    `ticket_hash` CHAR(64)     NOT NULL,
    `user_id`     BIGINT       NOT NULL,
    `zip_name`    VARCHAR(255) NOT NULL,
    `payload`     MEDIUMTEXT   NOT NULL,
    `expires_at`  DATETIME     NOT NULL,
    `created_at`  DATETIME     NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_zip_ticket_hash` (`ticket_hash`),
    KEY `idx_zip_ticket_expires` (`expires_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='打包下载短期票据';

-- ---------------------------------------------------------------------------
-- RAG 知识库空间、成员权限、文档绑定、主动授权编辑、事件发件箱与多轮问答历史
-- ---------------------------------------------------------------------------

DROP TABLE IF EXISTS `kb_space`;
CREATE TABLE `kb_space`
(
    `id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `kb_id`        VARCHAR(64)  NOT NULL COMMENT '对外知识库标识（UUID）',
    `name`         VARCHAR(100) NOT NULL COMMENT '知识库名称',
    `description`  VARCHAR(500) NOT NULL DEFAULT '' COMMENT '描述',
    `space_type`   VARCHAR(16)  NOT NULL DEFAULT 'PERSONAL' COMMENT 'PERSONAL / TEAM',
    `owner_id`     BIGINT       NOT NULL COMMENT '创建者/所有者 ID',
    `auto_folders` TEXT                  DEFAULT NULL COMMENT '自动纳管的本人目录前缀 JSON 数组',
    `create_time`  DATETIME     NOT NULL,
    `update_time`  DATETIME     NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_kb_id` (`kb_id`),
    KEY `idx_kb_owner` (`owner_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='RAG 知识库空间';

DROP TABLE IF EXISTS `kb_member`;
CREATE TABLE `kb_member`
(
    `id`          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `kb_id`       VARCHAR(64) NOT NULL COMMENT '所属知识库 ID',
    `user_id`     BIGINT      NOT NULL COMMENT '成员用户 ID',
    `role`        VARCHAR(16) NOT NULL DEFAULT 'VIEWER' COMMENT 'ADMIN / EDITOR / VIEWER',
    `create_time` DATETIME    NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_kb_member` (`kb_id`, `user_id`),
    KEY `idx_kb_member_user` (`user_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='知识库成员与角色';

DROP TABLE IF EXISTS `kb_file_binding`;
CREATE TABLE `kb_file_binding`
(
    `id`            BIGINT        NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `kb_id`         VARCHAR(64)   NOT NULL COMMENT '所属知识库 ID',
    `file_id`       VARCHAR(64)   NOT NULL COMMENT '关联 file_info.file_id',
    `file_hash`     CHAR(64)      NOT NULL COMMENT '当前版本内容 SHA-256',
    `file_name`     VARCHAR(255)  NOT NULL COMMENT '文件名',
    `relative_path` VARCHAR(4096) NOT NULL DEFAULT '' COMMENT '相对路径',
    `owner_id`      BIGINT        NOT NULL COMMENT '文件所有者 ID',
    `bind_source`   VARCHAR(16)   NOT NULL DEFAULT 'MANUAL' COMMENT 'MANUAL / AUTO_FOLDER',
    `index_status`  VARCHAR(16)   NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / INDEXING / FTS_ONLY / READY / FAILED / SKIPPED',
    `chunk_count`   INT           NOT NULL DEFAULT 0 COMMENT '切片数',
    `error_message` VARCHAR(500)           DEFAULT NULL COMMENT '失败或跳过说明',
    `active`        TINYINT       NOT NULL DEFAULT 1 COMMENT '1=有效 0=已解绑或文件在回收站',
    `indexed_at`    DATETIME               DEFAULT NULL,
    `create_time`   DATETIME      NOT NULL,
    `update_time`   DATETIME      NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_kb_file` (`kb_id`, `file_id`),
    KEY `idx_kb_binding_file` (`file_id`),
    KEY `idx_kb_binding_active` (`kb_id`, `active`, `index_status`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='知识库与文件绑定及索引状态';

DROP TABLE IF EXISTS `kb_edit_grant`;
CREATE TABLE `kb_edit_grant`
(
    `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    `kb_id`           VARCHAR(64)  NOT NULL COMMENT '所属知识库 ID',
    `file_id`         VARCHAR(64)  NOT NULL COMMENT '目标文件 ID',
    `owner_id`        BIGINT       NOT NULL COMMENT '文件所有者 ID',
    `grantee_user_id` BIGINT       NOT NULL COMMENT '申请人/被授权成员 ID',
    `initiated_by`    VARCHAR(16)  NOT NULL COMMENT 'REQUESTER / OWNER',
    `status`          VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / APPROVED / REJECTED / REVOKED',
    `reason`          VARCHAR(500) NOT NULL DEFAULT '' COMMENT '申请理由或授权说明',
    `expires_at`      DATETIME              DEFAULT NULL COMMENT '授权过期时间，NULL=长期有效',
    `decided_by`      BIGINT                DEFAULT NULL COMMENT '审批/操作人 ID',
    `decided_at`      DATETIME              DEFAULT NULL,
    `create_time`     DATETIME     NOT NULL,
    `update_time`     DATETIME     NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_edit_grant_lookup` (`kb_id`, `file_id`, `grantee_user_id`, `status`),
    KEY `idx_edit_grant_file` (`file_id`),
    KEY `idx_edit_grant_owner` (`owner_id`, `status`),
    KEY `idx_edit_grant_grantee` (`grantee_user_id`, `status`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='团队知识库文件主动授权编辑记录';

DROP TABLE IF EXISTS `rag_outbox_event`;
CREATE TABLE `rag_outbox_event`
(
    `id`              BIGINT      NOT NULL AUTO_INCREMENT COMMENT '自增主键（也作增量游标）',
    `event_type`      VARCHAR(32) NOT NULL COMMENT 'BINDING_UPSERT / BINDING_REMOVE / KB_DELETED',
    `kb_id`           VARCHAR(64) NOT NULL,
    `file_id`         VARCHAR(64)          DEFAULT NULL,
    `file_hash`       CHAR(64)             DEFAULT NULL,
    `payload`         TEXT        NOT NULL COMMENT '事件 JSON',
    `delivery_status` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / SENT / FAILED',
    `retry_count`     INT         NOT NULL DEFAULT 0,
    `next_retry_at`   DATETIME    NOT NULL,
    `created_at`      DATETIME    NOT NULL,
    `sent_at`         DATETIME             DEFAULT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_outbox_delivery` (`delivery_status`, `next_retry_at`, `id`),
    KEY `idx_outbox_sent` (`delivery_status`, `sent_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='RAG 索引同步发件箱';

DROP TABLE IF EXISTS `rag_session`;
CREATE TABLE `rag_session`
(
    `id`          BIGINT       NOT NULL AUTO_INCREMENT,
    `session_id`  VARCHAR(64)  NOT NULL,
    `user_id`     BIGINT       NOT NULL,
    `title`       VARCHAR(200) NOT NULL DEFAULT '新对话',
    `kb_ids_json` TEXT         NOT NULL COMMENT '会话关联的知识库 ID 列表 JSON',
    `strict_mode` TINYINT      NOT NULL DEFAULT 1 COMMENT '1=严格依据知识库 0=允许补充通用知识',
    `create_time` DATETIME     NOT NULL,
    `update_time` DATETIME     NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_rag_session_id` (`session_id`),
    KEY `idx_rag_session_user` (`user_id`, `update_time`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='RAG 问答会话';

DROP TABLE IF EXISTS `rag_message`;
CREATE TABLE `rag_message`
(
    `id`             BIGINT      NOT NULL AUTO_INCREMENT,
    `session_id`     VARCHAR(64) NOT NULL,
    `role`           VARCHAR(16) NOT NULL COMMENT 'user / assistant',
    `content`        MEDIUMTEXT  NOT NULL,
    `citations_json` MEDIUMTEXT           DEFAULT NULL,
    `retrieval_mode` VARCHAR(16)          DEFAULT NULL COMMENT 'HYBRID / FTS_ONLY',
    `create_time`    DATETIME    NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_rag_msg_session` (`session_id`, `id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='RAG 问答消息历史';
