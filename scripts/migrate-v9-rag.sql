-- file-hub v9 迁移：RAG 知识库空间、成员权限、文档绑定、主动授权编辑、事件发件箱与多轮问答历史。
-- 新库直接执行 src/main/resources/schema.sql 即可；已有库须在启动新版服务前执行本脚本。
-- 脚本幂等，可重复执行。
-- 用法：mysql -uroot -p <your_db> < scripts/migrate-v9-rag.sql
-- 请在命令行指定目标数据库，或先手动执行 USE `<your_db>`;（不硬编码库名以兼容自定义库名）

-- 1. download_ticket.kb_id & idx_ticket_kb
SET @kb_col_exists = (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'download_ticket' AND column_name = 'kb_id'
);
SET @kb_col_sql = IF(@kb_col_exists = 0,
    'ALTER TABLE `download_ticket` ADD COLUMN `kb_id` VARCHAR(64) DEFAULT NULL COMMENT ''关联知识库 ID；普通/分享票据为 NULL'' AFTER `share_version`',
    'SELECT ''download_ticket.kb_id already exists'' AS message'
);
PREPARE stmt FROM @kb_col_sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @idx_ticket_kb_exists = (
    SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 'download_ticket' AND index_name = 'idx_ticket_kb'
);
SET @idx_ticket_kb_sql = IF(@idx_ticket_kb_exists = 0,
    'ALTER TABLE `download_ticket` ADD KEY `idx_ticket_kb` (`kb_id`)',
    'SELECT ''idx_ticket_kb already exists'' AS message'
);
PREPARE stmt FROM @idx_ticket_kb_sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 2. kb_space
CREATE TABLE IF NOT EXISTS `kb_space`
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

-- 3. kb_member
CREATE TABLE IF NOT EXISTS `kb_member`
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

-- 4. kb_file_binding
CREATE TABLE IF NOT EXISTS `kb_file_binding`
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

-- 5. kb_edit_grant
CREATE TABLE IF NOT EXISTS `kb_edit_grant`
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

-- 6. rag_outbox_event
CREATE TABLE IF NOT EXISTS `rag_outbox_event`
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

-- 补齐历史表可能缺失的索引（幂等）
SET @idx_grant_file_exists = (
    SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 'kb_edit_grant' AND index_name = 'idx_edit_grant_file'
);
SET @idx_grant_file_sql = IF(@idx_grant_file_exists = 0,
    'ALTER TABLE `kb_edit_grant` ADD KEY `idx_edit_grant_file` (`file_id`)',
    'SELECT ''idx_edit_grant_file already exists'' AS message'
);
PREPARE stmt FROM @idx_grant_file_sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @idx_outbox_sent_exists = (
    SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 'rag_outbox_event' AND index_name = 'idx_outbox_sent'
);
SET @idx_outbox_sent_sql = IF(@idx_outbox_sent_exists = 0,
    'ALTER TABLE `rag_outbox_event` ADD KEY `idx_outbox_sent` (`delivery_status`, `sent_at`)',
    'SELECT ''idx_outbox_sent already exists'' AS message'
);
PREPARE stmt FROM @idx_outbox_sent_sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 7. rag_session
CREATE TABLE IF NOT EXISTS `rag_session`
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

-- 8. rag_message
CREATE TABLE IF NOT EXISTS `rag_message`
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
