package com.szb.agent.admin.core.provider;

import com.szb.agent.admin.common.enums.AiPlatformEnum;
import com.szb.agent.admin.domain.AiModel;
import org.springframework.ai.chat.model.ChatModel;

public interface ChatModelProvider {

    boolean support(AiPlatformEnum platformEnum);

    ChatModel buildChatModel(AiModel aimodel);
}
