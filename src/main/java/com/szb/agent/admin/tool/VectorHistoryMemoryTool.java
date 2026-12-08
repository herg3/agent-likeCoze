package com.szb.agent.admin.tool;

import cn.hutool.core.collection.CollUtil;
import com.szb.agent.admin.common.enums.AiModelTypeEnum;
import com.szb.agent.admin.common.enums.CommonStatusEnum;
import com.szb.agent.admin.common.util.ai.AiUtils;
import com.szb.agent.admin.domain.AiModel;
import com.szb.agent.admin.service.plan.AiModelService;
import jakarta.annotation.Resource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.document.Document;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
public class VectorHistoryMemoryTool implements BaseTool {
    @Resource
    private AiModelService aiModelService;

    // 元数据映射类型，指定会话 ID 和用户 ID 为 String 级别数值以对齐 Qdrant
    private static final Map<String, Class<?>> METADATA_TYPES = Map.of(
            "conversationId", String.class,
            "userId", String.class
    );

    @Tool(name="queryHistoryBySemantic",description = "当用户问及很久之前的内容或者上下文对话，或者上下文不存在的历史，进行语义搜索的时候，调用该方法")
    public String queryHistoryBySemantic(String query, ToolContext context){
        if(context == null || context.getContext()==null){
            return "【错误】无法获取 ToolContext，查询失败。";
        }
        Long conversationId = (Long) context.getContext().get(AiUtils.TOOL_CONTEXT_CONVERSATION_ID);
        if (conversationId == null) {
            return "【错误】无法获取 CONVERSATION_ID，长期语义记忆查询失败。";
        }
        try {
            List<AiModel> models = aiModelService.getModelListByStatusAndType(
                    CommonStatusEnum.ENABLE.getStatus(),
                    AiModelTypeEnum.EMBEDDING.getType(),
                    null
            );
            if (CollUtil.isEmpty(models)) {
                return "【查询结果】未能在系统中找到处于启用状态的 Embedding 模型，语义记忆查询失败。";
            }
            Long embeddingModelId = models.get(0).getId();

            VectorStore vectorStore = aiModelService.getOrCreateVectorStore(embeddingModelId, METADATA_TYPES);
            if (vectorStore == null) {
                return "【查询结果】无法获取 VectorStore 实例，语义记忆查询失败。";
            }
            FilterExpressionBuilder b = new FilterExpressionBuilder();
            Filter.Expression filter = b.eq("conversationId", conversationId.toString()).build();
            List<Document> segments = vectorStore.similaritySearch(
                    SearchRequest.builder()
                            .query(query)
                            .topK(20)
                            .filterExpression(filter)
                            .build()
            );
            if (CollUtil.isEmpty(segments)) {
                return String.format("【查询结果】未能在语义存档中找到与 '%s' 相关的历史对话记录。", query);
            }

            // 时间衰减：按记忆写入时间降序重排，新记忆优先展示（旧记忆自然沉底）
            segments = segments.stream()
                    .sorted(Comparator.comparing(
                            (Document d) -> {
                                Object t = d.getMetadata().get("createTime");
                                return t != null ? Long.parseLong(t.toString()) : 0L;
                            },
                            Comparator.reverseOrder()
                    ))
                    .collect(Collectors.toList());

            String semanticLog = segments.stream()
                    .map(Document::getText)
                    .collect(Collectors.joining("\n---\n"));

            return "【已成功查询到相关的语义历史记忆记录】:\n" + semanticLog;
        }catch(Exception e){
            return "【错误】执行向量检索异常: " + e.getMessage();
        }
    }
}
