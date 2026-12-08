package com.szb.agent.admin.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 异步任务线程池配置
 * <p>
 * 替代 Spring 默认的 SimpleAsyncTaskExecutor（每个任务新建一个线程，无上限，高并发下会打爆线程资源）。
 * 供所有 {@link org.springframework.scheduling.annotation.Async} 方法使用：
 * 记忆问答对向量化、Skill 向量化、知识库切片等"没人等、很慢、失败无所谓"的慢活。
 */
@Configuration
public class AsyncConfig {

    /**
     * 名为 taskExecutor 的线程池会被 Spring 的 @Async 默认执行器自动选中，
     * 因此无需修改每个 @Async 注解。
     */
    @Bean(name = "taskExecutor")
    public ThreadPoolTaskExecutor taskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        // 核心线程数：常驻，处理低峰期的异步慢活
        executor.setCorePoolSize(4);
        // 最大线程数：高峰扩容上限
        executor.setMaxPoolSize(16);
        // 队列容量：超出核心线程后的排队上限
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("agent-async-");
        // 队列满时由调用线程兜底执行，保证任务不丢（记忆沉淀宁可慢一点也不静默丢弃）
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }
}
