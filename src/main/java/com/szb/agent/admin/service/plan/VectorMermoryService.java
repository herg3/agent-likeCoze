package com.szb.agent.admin.service.plan;

import com.szb.agent.admin.domain.AiChatMessage;
import com.szb.agent.admin.domain.AiSkill;

import java.util.List;

public interface VectorMermoryService {
    void asyncVectorizeChatPair(AiChatMessage aiChatMessage, AiChatMessage aisistMessage);

    void deleteByConversationId(Long conversationId);

    void asyncVectorizeSkill(AiSkill skill);
    /**
     * 根据用户意图文本检索语义最匹配的技能 ID 列表
     *
     * @param queryText 用户输入文本或问题
     * @param topK      最多返回的候选技能数量
     * @return 匹配的技能 ID 列表
     */
    List<Long> searchSkillIds(String queryText, int topK);

    /**
     * 异步从向量数据库中删除指定技能的语义向量
     *
     * @param skillId 技能 ID
     */
    void asyncDeleteSkillVector(Long skillId);
}
