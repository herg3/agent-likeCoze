package com.szb.agent.admin.mapper;

import com.szb.agent.admin.common.mybatis.BaseMapperX;
import com.szb.agent.admin.domain.AiTrace;
import org.apache.ibatis.annotations.Mapper;

/**
 * AI 调用链路 Trace Mapper
 */
@Mapper
public interface AiTraceMapper extends BaseMapperX<AiTrace> {
}
