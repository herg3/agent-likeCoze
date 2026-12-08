package com.szb.agent.admin.service;

import com.szb.agent.admin.domain.AiTrace;
import com.szb.agent.admin.mapper.AiTraceMapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * 链路 Trace 异步记录器
 * <p>
 * 异步落库，不阻塞聊天主链路；记录失败仅告警，不影响业务。
 */
@Component
@Slf4j
public class TraceRecorder {

    @Resource
    private AiTraceMapper aiTraceMapper;

    @Async
    public void record(AiTrace trace) {
        try {
            aiTraceMapper.insert(trace);
        } catch (Exception e) {
            log.warn("[TraceRecorder][trace 记录失败，不影响主链路: {}]", e.getMessage());
        }
    }
}
