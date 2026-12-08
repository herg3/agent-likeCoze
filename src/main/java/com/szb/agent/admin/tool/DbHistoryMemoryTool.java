package com.szb.agent.admin.tool;

import cn.hutool.ai.AIUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.alibaba.cloud.ai.dashscope.api.ApiUtils;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.szb.agent.admin.common.util.ai.AiUtils;
import com.szb.agent.admin.domain.AiChatMessage;
import com.szb.agent.admin.mapper.AiChatMessageMapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.tokenizer.TokenCountEstimator;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
@Slf4j
@Component
public class DbHistoryMemoryTool implements BaseTool {

    @Resource
    private AiChatMessageMapper aiChatMessageMapper;
    @Autowired
    private TokenCountEstimator tokenCountEstimator;

    @Tool(name="query_historical_conversation",description = "查询当前会话在数据库中的较早历史聊天记录。当用户问及很久以前讨论过的内容、或者上下文对话中不存在的历史事实时调用。参数 query 是要查询的历史内容的关键字或简要意图。")
    public String queryHistoricalConversation(String query , ToolContext toolContext){
        if(toolContext==null||toolContext.getContext()==null){
            return "错误，无法获取context，查询失败";
        }

        Long conversationId = (Long) toolContext.getContext().get(AiUtils.TOOL_CONTEXT_CONVERSATION_ID);
        if(conversationId==null){
            return "【错误】无法在 ToolContext 中获取 CONVERSATION_ID，长期记忆查询失败。";
        }
        LambdaQueryWrapper<AiChatMessage> queryWrapper = new LambdaQueryWrapper<AiChatMessage>()
                .eq(AiChatMessage::getConversationId,conversationId);

        if(StrUtil.isNotEmpty(query)){
            queryWrapper.and(wrapper -> wrapper
                    .like(AiChatMessage::getContent,query)
                    .or()
                    .like(AiChatMessage::getReasoningContent,query));
        }
        queryWrapper.orderByDesc(AiChatMessage::getId).last("LIMIT 20");

        List<AiChatMessage> aiChatMessages = aiChatMessageMapper.selectList(queryWrapper);
        if (CollUtil.isEmpty(aiChatMessages)) {
            return String.format("【查询结果】未能在长期存档中找到与 '%s' 相关的历史消息记录。", query);
        }
        int currentTokens=0;
        int maxTokens = 8000;
        List<AiChatMessage> messages = new ArrayList<>();
        for(AiChatMessage mes : aiChatMessages){
            int tokens = tokenCountEstimator.estimate(mes.getContent());
            if(maxTokens<tokens+currentTokens){
                log.warn("数据库召回的 Token 总数已达预算上限 [{}], 触发动态裁剪，其余低得分切片已被截断。", maxTokens);
                break;
            }
            currentTokens+=tokens;
            messages.add(mes);
        }
        aiChatMessages=messages;

        // 翻转回时间正序排列
        CollUtil.reverse(aiChatMessages);
        // 拼接成可读的聊天历史日志文本返回给模型
        String historyLog = aiChatMessages.stream().map(msg -> {
            String sender = "user".equalsIgnoreCase(msg.getType()) ? "用户" : "助手";
            return String.format("[%s]: %s", sender, msg.getContent());
        }).collect(Collectors.joining("\n"));

        return "【已成功查询到相关的长期历史对话记录】:\n" + historyLog;


    }

}
