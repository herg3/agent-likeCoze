package com.szb.agent.admin.core;

import cn.hutool.core.util.ArrayUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.extra.spring.SpringUtil;
import com.alibaba.cloud.ai.model.RerankModel;
import com.szb.agent.admin.common.enums.AiPlatformEnum;
import com.szb.agent.admin.common.util.collection.ArrayUtils;
import com.szb.agent.admin.core.provider.ChatModelProvider;
import com.szb.agent.admin.domain.AiModel;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.TokenCountBatchingStrategy;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.qdrant.QdrantVectorStore;
import org.springframework.ai.vectorstore.qdrant.autoconfigure.QdrantVectorStoreProperties;
import org.springframework.ai.zhipuai.ZhiPuAiEmbeddingModel;
import org.springframework.ai.zhipuai.ZhiPuAiEmbeddingOptions;
import org.springframework.ai.zhipuai.api.ZhiPuAiApi;
import org.springframework.ai.zhipuai.api.ZhiPuAiImageApi;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
@Slf4j
public class AiModelFactoryImpl implements AiModelFactory{



      private final Map<String,Object> aiModelCahcheMap=new ConcurrentHashMap<>();
      private final List<ChatModelProvider> chatModelProviders;
      public AiModelFactoryImpl(List<ChatModelProvider> chatModelProviders){
          this.chatModelProviders=chatModelProviders;
      }

    @Override
    public ChatModel getOrCreatrModel(AiModel aiModel) {
        String cacheKey = buildClientCacheKey(
                aiModel.getClass(),
                aiModel.getModel()
                ,aiModel.getId()
                ,aiModel.getName()
                ,aiModel.getPlatform()
        );
        AiPlatformEnum platformEnum = AiPlatformEnum.validatePlatform(aiModel.getPlatform());

       return (ChatModel)aiModelCahcheMap.computeIfAbsent(cacheKey,key->
               chatModelProviders.stream()
                       .filter(chatModelProvider -> chatModelProvider.support(platformEnum))
                       .findFirst()
                       .orElseThrow(()->new IllegalArgumentException("暂不支持该平台"))
                       .buildChatModel(aiModel)
               );

    }


    private String buildClientCacheKey(Class<?> clazz, Object... params) {
          if(ArrayUtil.isAllEmpty(params)){
              return  clazz.getName();
          }
          return StrUtil.format("{}_{}", clazz.getName(), ArrayUtil.join(params, "_"));
    }

    @Override
    public EmbeddingModel getOrCreateEmbeddingModel(AiModel aiModel) {
        String cacheKey = buildClientCacheKey(
                aiModel.getClass(),
                aiModel.getModel()
                ,aiModel.getId()
                ,aiModel.getName()
                ,aiModel.getPlatform()
        );
        AiPlatformEnum platform=AiPlatformEnum.validatePlatform(aiModel.getPlatform());
        return (EmbeddingModel)aiModelCahcheMap.computeIfAbsent(cacheKey,key->
              switch (platform){
                  case DASHSCOPE ->  buildDashscopeEmbeddingModel(aiModel);
                  case ZHI_PU ->  buildZhiPuEmbeddingModel(aiModel);
                  default -> throw new IllegalArgumentException("暂不支持该平台");
              }
        );
    }

    private EmbeddingModel buildZhiPuEmbeddingModel(AiModel aiModel) {
        ZhiPuAiApi zhiPuAiApi = ZhiPuAiApi.builder()
                .apiKey(aiModel.getApikey())
                .build();
        ZhiPuAiEmbeddingOptions zhiPuAiEmbeddingOptions = ZhiPuAiEmbeddingOptions.builder().model(aiModel.getModel()).build();
        return new ZhiPuAiEmbeddingModel(zhiPuAiApi, MetadataMode.EMBED,zhiPuAiEmbeddingOptions);
    }

    private EmbeddingModel buildDashscopeEmbeddingModel(AiModel aiModel) {
        // 阿里云已下线原生文本嵌入端点，官方 SDK 的 DashScopeEmbeddingModel 仍走原生端点且 body 为原生格式无法配置切换，
        // 改用自建的兼容模式客户端，直接调用 /compatible-mode/v1/embeddings 端点
        return new DashScopeCompatEmbeddingModel(aiModel.getApikey(), aiModel.getModel());
    }

    @Override
    public VectorStore getOrCreateVectorStore(Class<? extends VectorStore> type, EmbeddingModel embeddingModel, Map<String, Class<?>> metadataFields) {
        String cacheKey = buildClientCacheKey(VectorStore.class, embeddingModel, type);

        return (VectorStore) aiModelCahcheMap.computeIfAbsent(cacheKey, key -> {
            if (type == QdrantVectorStore.class) {
                return buildQdrantVectorStore(embeddingModel);
            }
            //todo 后续扩展
            throw new IllegalArgumentException(StrUtil.format("未知类型({})", type));
        });
    }

    private VectorStore buildQdrantVectorStore(EmbeddingModel embeddingModel) {
        QdrantVectorStoreProperties properties = SpringUtil.getBean(QdrantVectorStoreProperties.class);
        QdrantGrpcClient.Builder grpcClientBuilder = QdrantGrpcClient.newBuilder(
                properties.getHost(),
                properties.getPort(),
                properties.isUseTls());
        if (StrUtil.isNotEmpty(properties.getApiKey())) {
            grpcClientBuilder.withApiKey(properties.getApiKey());
        }
        QdrantClient qdrantClient = new QdrantClient(grpcClientBuilder.build());

        String collectionName = StrUtil.blankToDefault(properties.getCollectionName(), "knowledge_segment");
        QdrantVectorStore vectorStore = QdrantVectorStore.builder(qdrantClient, embeddingModel)
                .collectionName(collectionName)
                .initializeSchema(properties.isInitializeSchema())
                .batchingStrategy(new TokenCountBatchingStrategy())
                .build();
        // Spring AI 1.1.7 的建集合逻辑位于 afterPropertiesSet()（InitializingBean 回调），
        // 工厂手动 new 的实例不走 Spring 容器生命周期，该回调不会被触发，必须手动调用一次，
        // 否则 Qdrant 集合不存在，add 时抛 NOT_FOUND: Collection doesn't exist
        try {
            vectorStore.afterPropertiesSet();
        } catch (Exception e) {
            throw new RuntimeException(StrUtil.format("初始化 Qdrant 集合({})失败", collectionName), e);
        }
        return vectorStore;
    }

    @Override
    public RerankModel getOrCreateRerankModel(AiModel aiModel) {
        String cacheKey = buildClientCacheKey(RerankModel.class,
                aiModel.getId(),
                aiModel.getName(),
                aiModel.getModel(),
                aiModel.getPlatform());
        AiPlatformEnum platform = AiPlatformEnum.validatePlatform(aiModel.getPlatform());

        return (RerankModel) aiModelCahcheMap.computeIfAbsent(cacheKey, key -> switch (platform) {
            case DASHSCOPE -> buildDashScopeRerankModel(aiModel);
            default -> throw new IllegalArgumentException(StrUtil.format("该平台({})暂不支持重排模型", platform));
        });
    }

    private RerankModel buildDashScopeRerankModel(AiModel aiModel) {
        // 阿里云已下线原生重排端点，官方 SDK 的 DashScopeRerankModel 仍走原生端点（实测 403）且不读取数据库配置的模型名，
        // 改用自建的兼容模式客户端，直接调用 /compatible-api/v1/reranks 端点
        return new DashScopeCompatRerankModel(aiModel.getApikey(), aiModel.getModel());
    }

    @Override
    public void evictModelCache(Long modelId) {
        if (modelId == null) {
            return;
        }
        aiModelCahcheMap.keySet().removeIf(key -> key.contains("#" + modelId + "_") || key.contains("#" + modelId));
        log.info("[evictModelCache][以成功清理模型(ID:{})对应的 API 客户端缓存]", modelId);

    }
}
