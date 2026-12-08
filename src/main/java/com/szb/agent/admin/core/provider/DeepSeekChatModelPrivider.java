package com.szb.agent.admin.core.provider;

import com.szb.agent.admin.common.enums.AiPlatformEnum;
import com.szb.agent.admin.domain.AiModel;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.deepseek.DeepSeekChatModel;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

@Component
public class DeepSeekChatModelPrivider implements ChatModelProvider{

    private final WebClient.Builder wenClientBuilder;
    private final ToolCallingManager toolCallingManager;
    //在构造组件的时候需要注入这个工具调用管理器，这样被@tool标注的方法就可以被调用
    public DeepSeekChatModelPrivider(WebClient.Builder wenClientBuilder, ToolCallingManager toolCallingManager) {
        this.wenClientBuilder = wenClientBuilder;
        this.toolCallingManager = toolCallingManager;
    }
    @Override
    public boolean support(AiPlatformEnum platformEnum) {
        return platformEnum== AiPlatformEnum.DEEP_SEEK;
    }

    @Override
    public ChatModel buildChatModel(AiModel aimodel) {
        DeepSeekApi deepSeekApi=DeepSeekApi.builder()
                .apiKey(aimodel.getApikey())
                .webClientBuilder(wenClientBuilder)
                .build();

        DeepSeekChatOptions chatOptions=DeepSeekChatOptions.builder()
                .model(aimodel.getModel())
                .maxTokens(aimodel.getMaxTokens())
                .temperature(aimodel.getTemperature())
                .build();

        return DeepSeekChatModel.builder()
                .deepSeekApi(deepSeekApi)
                .defaultOptions(chatOptions)
                .toolCallingManager(toolCallingManager).build();
    }
}
