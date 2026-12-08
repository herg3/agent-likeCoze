-- AI 调用链路 Trace 表（可观测性）
-- 执行方式：mysql -h<host> -u<user> -p agent-law < docs/sql/ai_trace.sql

CREATE TABLE IF NOT EXISTS `ai_trace` (
    `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `trace_id`        VARCHAR(64)  NOT NULL COMMENT '链路唯一标识',
    `conversation_id` BIGINT       DEFAULT NULL COMMENT '对话编号',
    `user_id`         BIGINT       DEFAULT NULL COMMENT '用户编号',
    `type`            VARCHAR(32)  DEFAULT NULL COMMENT '事件类型：chat/plan/graph',
    `model`           VARCHAR(128) DEFAULT NULL COMMENT '模型名',
    `status`          TINYINT      DEFAULT 0 COMMENT '状态：0运行中/1成功/2失败',
    `prompt_tokens`   INT          DEFAULT NULL COMMENT '提示词 token 数',
    `completion_tokens` INT        DEFAULT NULL COMMENT '生成 token 数',
    `cost_ms`         BIGINT       DEFAULT NULL COMMENT '耗时（毫秒）',
    `error_msg`       VARCHAR(1024) DEFAULT NULL COMMENT '错误信息',
    `creator`         VARCHAR(64)  DEFAULT NULL,
    `create_time`     DATETIME     DEFAULT NULL,
    `updater`         VARCHAR(64)  DEFAULT NULL,
    `update_time`     DATETIME     DEFAULT NULL,
    `deleted`         TINYINT      DEFAULT 0 COMMENT '逻辑删除：0未删/1已删',
    PRIMARY KEY (`id`),
    KEY `idx_trace_id` (`trace_id`),
    KEY `idx_conversation_id` (`conversation_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 调用链路 Trace';
