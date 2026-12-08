package com.szb.agent.admin.core;

import com.szb.agent.admin.domain.AiModel;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.Map;

public interface AiModelFactory {

    ChatModel getOrCreatrModel(AiModel aiModel);

    EmbeddingModel getOrCreateEmbeddingModel(AiModel aiModel);

    VectorStore getOrCreateVectorStore(Class<? extends VectorStore> type,
                                       EmbeddingModel embeddingModel,
                                       Map<String, Class<?>> metadataFields);

    com.alibaba.cloud.ai.model.RerankModel getOrCreateRerankModel(AiModel aiModel);

    void evictModelCache(Long modelId);
}
