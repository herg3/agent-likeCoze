package com.szb.agent.admin.service.impl;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.szb.agent.admin.common.enums.AiModelTypeEnum;
import com.szb.agent.admin.common.enums.CommonStatusEnum;
import com.szb.agent.admin.domain.AiChatMessage;
import com.szb.agent.admin.domain.AiModel;
import com.szb.agent.admin.domain.AiSkill;
import com.szb.agent.admin.service.plan.AiModelService;
import com.szb.agent.admin.service.plan.VectorMermoryService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
@Slf4j
public class VectorMermoryServiceImpl implements VectorMermoryService {

    @Lazy
    @Resource
    private AiModelService aiModelService;
    // 元数据映射类型，指定会话 ID 和用户 ID 为 String 级别数值以对齐 Qdrant
    private static final Map<String, Class<?>> METADATA_TYPES = Map.of(
            "conversationId", String.class,
            "userId", String.class,
            "msgType", String.class,
            "userMessageId", String.class,
            "assistantMessageId", String.class,
            "createTime", String.class
    );
    private static final Map<String, Class<?>> SKILL_METADATA_TYPES = Map.of(
            "skillId", String.class,
            "msgType", String.class
    );

    @Override
    @Async
    public void asyncVectorizeChatPair(AiChatMessage userMessage, AiChatMessage aisistMessage) {
        List<AiModel> models = aiModelService.getModelListByStatusAndType(
                CommonStatusEnum.ENABLE.getStatus(),
                AiModelTypeEnum.EMBEDDING.getType(),
                null
        );
        if(CollUtil.isEmpty(models)){
            log.warn("[asyncVectorizeChatPair][无启用的 EMBEDDING 模型，跳过向量化]");
            return;
        }
        Long id = models.get(0).getId();
        VectorStore vectorStore = aiModelService.getOrCreateVectorStore(id, METADATA_TYPES);
        if(vectorStore==null){
            return;
        }
        String chunkText = String.format("[历史对话记录]\n 用户提问：%s,助手回复：%s"
                ,userMessage.getContent(),aisistMessage.getContent());

        // 去重：同会话已有高度相似记忆时跳过本次沉淀，避免重复堆积
        try {
            FilterExpressionBuilder filterBuilder = new FilterExpressionBuilder();
            Filter.Expression filter = filterBuilder
                    .eq("conversationId", userMessage.getConversationId().toString())
                    .build();
            List<Document> similar = vectorStore.similaritySearch(
                    SearchRequest.builder()
                            .query(chunkText)
                            .topK(1)
                            .similarityThreshold(0.95)
                            .filterExpression(filter)
                            .build()
            );
            if (CollUtil.isNotEmpty(similar)) {
                log.info("[asyncVectorizeChatPair][检测到同会话高度相似记忆，跳过重复沉淀]");
                return;
            }
        } catch (Exception e) {
            log.warn("[asyncVectorizeChatPair][去重检索异常，回退正常写入: {}]", e.getMessage());
        }

        Document document = new Document(chunkText);
        document.getMetadata().put("conversationId",userMessage.getConversationId().toString());
        document.getMetadata().put("userId",userMessage.getUserId().toString());
        document.getMetadata().put("msgType","history_message");
        document.getMetadata().put("userMessageId",userMessage.getId().toString());
        document.getMetadata().put("assistantMessageId", aisistMessage.getId().toString());
        document.getMetadata().put("createTime", String.valueOf(System.currentTimeMillis()));



        vectorStore.add(List.of(document));


    }
    @Override
    @Async
    public void asyncVectorizeSkill(AiSkill skill) {
        if (skill == null || skill.getId() == null) {
            return;
        }
        // 若技能已被禁用，则直接从向量库中移除该技能向量，避免 Skill RAG 错误召回
        if (skill.getStatus() != null && CommonStatusEnum.DISABLE.getStatus().equals(skill.getStatus())) {
            asyncDeleteSkillVector(skill.getId());
            return;
        }
        try {
            List<AiModel> models = aiModelService.getModelListByStatusAndType(
                    CommonStatusEnum.ENABLE.getStatus(),
                    AiModelTypeEnum.EMBEDDING.getType(),
                    null
            );
            if (CollUtil.isEmpty(models)) {
                log.warn("[Skill RAG] 未能在系统中找到处于启用状态的 Embedding 模型，跳过技能向量写入。");
                return;
            }
            Long embeddingModelId = models.get(0).getId();
            VectorStore vectorStore =  aiModelService.getOrCreateVectorStore(embeddingModelId, SKILL_METADATA_TYPES);
            if (vectorStore == null) {
                log.warn("[Skill RAG] 无法创建或获取 VectorStore 实例，跳过技能向量写入。");
                return;
            }

            String chunkText = String.format("【技能编码】%s\n【显示名称】%s\n【功能描述】%s",
                    skill.getName(),
                    StrUtil.nullToDefault(skill.getDisplayName(), ""),
                    StrUtil.nullToDefault(skill.getDescription(), ""));

            String docId = getSkillDocumentId(skill.getId());
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("skillId", skill.getId().toString());
            metadata.put("msgType", "skill_vector");

            Document document = new Document(docId, chunkText, metadata);

            // Qdrant 在收到相同 Point ID (UUID) 的数据时，会自动执行 Upsert 覆盖更新现有向量与元数据
            vectorStore.add(List.of(document));
            log.info("[Skill RAG] 成功为技能 id={}, name={} 异步更新/写入 Qdrant 向量索引, docId={}", skill.getId(), skill.getName(), docId);
        } catch (Exception e) {
            log.error("[Skill RAG] 技能向量化写入异常, skillId={}", skill.getId(), e);
        }
    }

    @Override
    @Async
    public void asyncDeleteSkillVector(Long skillId) {
        if (skillId == null) {
            return;
        }
        try {
            List<AiModel> models = aiModelService.getModelListByStatusAndType(
                    CommonStatusEnum.ENABLE.getStatus(),
                    AiModelTypeEnum.EMBEDDING.getType(),
                    null
            );
            if (CollUtil.isEmpty(models)) {
                return;
            }
            Long embeddingModelId = models.get(0).getId();
            VectorStore vectorStore = aiModelService.getOrCreateVectorStore(embeddingModelId, SKILL_METADATA_TYPES);
            if (vectorStore == null) {
                return;
            }

            String docId = getSkillDocumentId(skillId);
            vectorStore.delete(List.of(docId));
            log.info("[Skill RAG] 成功从 Qdrant 向量库删除技能向量, skillId={}, docId={}", skillId, docId);
        } catch (Exception e) {
            log.error("[Skill RAG] 从 Qdrant 向量库删除技能向量发生异常, skillId={}", skillId, e);
        }
    }
    public static String getSkillDocumentId(Long skillId) {
        return UUID.nameUUIDFromBytes(("ai_skill_" + skillId).getBytes(StandardCharsets.UTF_8)).toString();
    }
    @Override
    public List<Long> searchSkillIds(String queryText, int topK) {
        if (StrUtil.isBlank(queryText)) {
            return List.of();
        }
        try {
            List<AiModel> models = aiModelService.getModelListByStatusAndType(
                    CommonStatusEnum.ENABLE.getStatus(),
                    AiModelTypeEnum.EMBEDDING.getType(),
                    null
            );
            if (CollUtil.isEmpty(models)) {
                return List.of();
            }
            Long embeddingModelId = models.get(0).getId();
            VectorStore vectorStore =aiModelService.getOrCreateVectorStore(embeddingModelId, SKILL_METADATA_TYPES);
            if (vectorStore == null) {
                return List.of();
            }

            FilterExpressionBuilder b = new FilterExpressionBuilder();
            Filter.Expression filter = b.eq("msgType", "skill_vector").build();

            List<Document> documents = vectorStore.similaritySearch(
                    SearchRequest.builder()
                            .query(queryText)
                            .topK(Math.max(1, topK))
                            .filterExpression(filter)
                            .build()
            );

            if (CollUtil.isEmpty(documents)) {
                return List.of();
            }

            return documents.stream()
                    .map(doc -> doc.getMetadata().get("skillId"))
                    .filter(Objects::nonNull)
                    .map(obj -> Long.parseLong(obj.toString()))
                    .distinct()
                    .toList();
        } catch (Exception e) {
            log.warn("[Skill RAG] 检索相似技能发生异常, query: {}", queryText, e);
            return List.of();
        }
    }

    @Override
    public void deleteByConversationId(Long messageId) {
        List<AiModel> models = aiModelService.getModelListByStatusAndType(
                CommonStatusEnum.ENABLE.getStatus(),
                AiModelTypeEnum.EMBEDDING.getType(),null
        );
        if(models.isEmpty()){
            return;
        }
        VectorStore vectorStore = aiModelService.getOrCreateVectorStore(models.get(0).getId(),METADATA_TYPES);
        String id  = messageId.toString();
        vectorStore.delete(new FilterExpressionBuilder().eq("userMessageId", id).build());
        vectorStore.delete(new FilterExpressionBuilder().eq("assistantMessageId", id).build());
    }
}
