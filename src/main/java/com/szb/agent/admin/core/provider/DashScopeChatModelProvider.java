package com.szb.agent.admin.core.provider;

import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.alibaba.cloud.ai.dashscope.spec.DashScopeModel;
import com.szb.agent.admin.common.enums.AiPlatformEnum;
import com.szb.agent.admin.domain.AiModel;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.stereotype.Component;

@Component
public class DashScopeChatModelProvider implements ChatModelProvider {

    private final org.springframework.web.reactive.function.client.WebClient.Builder webClientBuilder;
    private final ToolCallingManager toolCallingManager;

    public DashScopeChatModelProvider(org.springframework.web.reactive.function.client.WebClient.Builder webClientBuilder, ToolCallingManager toolCallingManager){
        this.webClientBuilder = webClientBuilder;
        this.toolCallingManager=toolCallingManager;
    }
    @Override
    public boolean support(AiPlatformEnum platformEnum) {
       return platformEnum== AiPlatformEnum.DASHSCOPE;
    }

    @Override
    public ChatModel buildChatModel(AiModel aimodel) {
        DashScopeApi dashScopeApi =DashScopeApi.builder()
                .apiKey(aimodel.getApikey())
                .webClientBuilder(webClientBuilder)//使用连接池的连接
                .build();

        DashScopeChatOptions dashScopeChatOptions=DashScopeChatOptions.builder()
                .model(aimodel.getModel())
                .temperature(aimodel.getTemperature())
                .maxToken(aimodel.getMaxTokens())
                .build();

         return DashScopeChatModel.builder()
                .dashScopeApi(dashScopeApi)
                .defaultOptions(dashScopeChatOptions)
                .toolCallingManager(toolCallingManager)
                .build();
    }
}
