package com.szb.agent.admin.common.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 单 Agent 规划子任务状态枚举（状态机：TODO -> RUNNING -> DONE / FAILED / SKIPPED）
 */
@Getter
@AllArgsConstructor
public enum TaskStatusEnum {

    TODO("待执行"),
    RUNNING("正在执行"),
    DONE("执行成功并通过反思审查"),
    FAILED("超过单步重试上限仍失败"),
    SKIPPED("因动态重规划被修剪跳过");

    /** 状态描述 */
    private final String desc;

}