package com.szb.agent.admin.skill;

import cn.hutool.core.util.StrUtil;
import com.szb.agent.admin.domain.AiSkill;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.function.BiFunction;

/**
 * 动态 Skill 工具回调实现类
 * <p>
 * 将数据库中动态热加载的 AiSkill 包装为 Spring AI 可调用的 ToolCallback
 */
@Slf4j
public class DynamicSkillToolCallback implements ToolCallback {

    private final ToolDefinition toolDefinition;
    @Getter
    private final AiSkill skill;
    private final BiFunction<AiSkill, String, String> executor;

    public DynamicSkillToolCallback(AiSkill skill, BiFunction<AiSkill, String, String> executor) {
        this.skill = skill;
        this.executor = executor;
        String schema = StrUtil.blankToDefault(skill.getInputSchema(), "{\"type\":\"object\",\"properties\":{}}");
        this.toolDefinition = ToolDefinition.builder()
                .name(buildSafeToolName(skill))
                .description(StrUtil.nullToDefault(skill.getDescription(), skill.getDisplayName()))
                .inputSchema(schema)
                .build();
    }

    /**
     * 将技能名合法化为模型可报号的工具名：仅保留字母/数字/下划线，其余字符压成下划线，
     * 避免中文名或特殊字符导致模型报号漂移、供应商 schema 校验 400。
     * 合法化后为空（如纯中文名）时兜底为 skill_<id>，保证工具名非空。
     */
    private static String buildSafeToolName(AiSkill skill) {
        String raw = skill.getName() == null ? "" : skill.getName().replaceAll("[^a-zA-Z0-9_]", "_");
        return raw.isBlank() ? ("skill_" + skill.getId()) : raw;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return this.toolDefinition;
    }

    @Override
    public String call(String arguments) {
        log.info("[DynamicSkillToolCallback] 触发动态技能回调, name: {}, arguments: {}", skill.getName(), arguments);
        try {
            return executor.apply(skill, arguments);
        } catch (Exception e) {
            log.error("[DynamicSkillToolCallback] 技能执行失败, name: {}", skill.getName(), e);
            return "技能执行发生错误: " + e.getMessage();
        }
    }
}
