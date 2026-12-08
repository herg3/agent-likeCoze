package com.szb.agent.admin.config;

import ch.qos.logback.core.rolling.helper.TokenConverter;
import com.szb.agent.admin.common.context.ReactiveContextFilter;
import com.szb.agent.admin.common.minio.MinioAutoConfiguration;
import com.szb.agent.admin.core.AiModelFactory;
import com.szb.agent.admin.core.AiModelFactoryImpl;
import com.szb.agent.admin.core.provider.ChatModelProvider;
import com.szb.agent.admin.tool.BaseTool;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.tokenizer.TokenCountEstimator;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.ai.vectorstore.qdrant.autoconfigure.QdrantVectorStoreProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.util.List;

@Configuration
@EnableConfigurationProperties({QdrantVectorStoreProperties.class})
@Import(MinioAutoConfiguration.class)
public class AiAutoConfiguration {


    /**
     * 注册多模型平台 API 客户端工厂单例 Bean (AiModelFactory)
     * <p>
     * 采用策略模式：自动注入容器中所有实现 {@link ChatModelProvider} 的组件（如 DashScopeProvider、DeepSeekProvider），
     * 使得模型工厂支持零代码修改拓展新厂商客户端。
     *
     * @param chatModelProviders 智能体模型构建策略实现组件列表
     * @return AiModelFactory 工厂实例
     */
    @Bean
    public AiModelFactory aiModelFactory(List<ChatModelProvider> chatModelProviders){
        return new AiModelFactoryImpl(chatModelProviders);
    }



    /**
     * 注册大模型 Token 数量估算器 (TokenCountEstimator)
     * <p>
     * 默认使用基于 JTokkit (Tiktoken 算法库) 的高效本地估算器，
     * 用于在进行 Prompt 截断与 RAG 向量分片批处理时精准估算 Token 消耗。
     *
     * @return TokenCountEstimator 实例
     */
    @Bean
    @ConditionalOnMissingBean
    public TokenCountEstimator tokenCountEstimator(){
        return new JTokkitTokenCountEstimator();
    }

    /**
     * 注册 Reactor WebFlux 响应式请求上下文过滤器 (ReactiveContextFilter)
     * <p>
     * 作用：在 WebFlux 异步 EventLoop 管道处理过程中，将请求头中的 User-ID、Tenant-ID 等上下文信息
     * 安全绑定到 Reactor Subscriber Context 中，保障全链路响应式调用的数据隔离。
     *
     * @return ReactiveContextFilter 实例
     */
    @Bean
    public ReactiveContextFilter reactiveContextFilter(){
        return new ReactiveContextFilter();
    }




    @Bean
    public MethodToolCallbackProvider methodToolCallbackProvider(List<BaseTool> tools){
        return MethodToolCallbackProvider.builder()
                .toolObjects(tools.toArray()).build();
    }
/*具体系四角：Provider 是工厂（启动时把 @Tool 方法包装成 ToolCallback），Resolver 是查号台（toolName→ToolCallback 的 Map，O(1) 查表），
Manager 是调度者（拿模型报的名字查表并触发 call()），ToolCallback 是分机（包装了注解信息+参数转换+真实方法）。
 一句话：工厂造档案，查号台管档案，模型点名，调度者取档拨号。*/


}
