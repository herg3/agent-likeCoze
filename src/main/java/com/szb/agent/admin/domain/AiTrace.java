package com.szb.agent.admin.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.szb.agent.admin.common.pojo.BaseEntity;
import lombok.*;

/**
 * AI 调用链路 Trace 记录（可观测性）
 * <p>
 * 一次用户请求的所有事件共用同一个 traceId，用于全链路追踪与成本审计。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(callSuper = true)
@TableName("ai_trace")
public class AiTrace extends BaseEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 链路唯一标识（同一次请求的所有事件共用） */
    private String traceId;

    private Long conversationId;

    private Long userId;

    /** 事件类型：chat / plan / graph */
    private String type;

    /** 模型名 */
    private String model;

    /** 状态：0 运行中 / 1 成功 / 2 失败 */
    private Integer status;

    /** 提示词 token 数 */
    private Integer promptTokens;

    /** 生成 token 数 */
    private Integer completionTokens;

    /** 耗时（毫秒） */
    private Long costMs;

    /** 错误信息 */
    private String errorMsg;
}
