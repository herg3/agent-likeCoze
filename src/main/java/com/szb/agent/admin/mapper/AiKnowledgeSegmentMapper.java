package com.szb.agent.admin.mapper;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.github.yulichang.wrapper.MPJLambdaWrapper;
import com.szb.agent.admin.common.mybatis.BaseMapperX;
import com.szb.agent.admin.common.mybatis.LambdaQueryWrapperX;
import com.szb.agent.admin.common.mybatis.MPJLambdaWrapperX;
import com.szb.agent.admin.common.pojo.PageResult;
import com.szb.agent.admin.controller.admin.vo.AiKnowledgeSegmentPageReqVO;
import com.szb.agent.admin.controller.admin.vo.AiKnowledgeSegmentProcessRespVO;
import com.szb.agent.admin.domain.AiKnowledgeSegment;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

@Mapper
public interface AiKnowledgeSegmentMapper extends BaseMapperX<AiKnowledgeSegment> {

    default PageResult<AiKnowledgeSegment> selectPage(AiKnowledgeSegmentPageReqVO pageReqVO){
        return selectPage(pageReqVO, new LambdaQueryWrapperX<AiKnowledgeSegment>()
                        .eq(AiKnowledgeSegment::getKnowledgeId , pageReqVO.getDocumentId())
                        .likeIfPresent(AiKnowledgeSegment::getContent, pageReqVO.getContent())
                        .eqIfPresent(AiKnowledgeSegment::getStatus, pageReqVO.getStatus())
                        .orderByDesc(AiKnowledgeSegment::getId)
        );
    }

    default List<AiKnowledgeSegment> selectListByKnowledgeAndStatus(Long knowledgeId, Integer status){
        return selectList(new LambdaQueryWrapperX<AiKnowledgeSegment>()
                .eq(AiKnowledgeSegment::getKnowledgeId, knowledgeId)
                .eq(AiKnowledgeSegment::getStatus, status)
        );
    }

     default List<AiKnowledgeSegment> selectListByDocumentId(Long documentId){
        return selectList(new LambdaQueryWrapperX<AiKnowledgeSegment>()
                .eq(AiKnowledgeSegment::getDocumentId, documentId)
        );
     }

    default List<AiKnowledgeSegmentProcessRespVO> selectPossessList(List<Long> documentIds){
        MPJLambdaWrapper<AiKnowledgeSegment> wrapperX = new MPJLambdaWrapperX<AiKnowledgeSegment>()
                .selectAs(AiKnowledgeSegment::getDocumentId, AiKnowledgeSegmentProcessRespVO::getDocumentId)
                .selectCount(AiKnowledgeSegment::getId, AiKnowledgeSegmentProcessRespVO::getCount)
                .select("COUNT( case when vector_id is not null and vector_id <> '"+AiKnowledgeSegment.VECTOR_ID_EMPTY+"' then 1 else null end) as embeddingCount")
                .in(AiKnowledgeSegment::getId,documentIds)
                .groupBy(AiKnowledgeSegment::getDocumentId);
        return selectJoinList(AiKnowledgeSegmentProcessRespVO.class,wrapperX);
    }

    default List<AiKnowledgeSegment> selectListByVectorId(List<String> vectorIds){
        return selectList(new LambdaQueryWrapperX<AiKnowledgeSegment>()
                .in(AiKnowledgeSegment::getVectorId, vectorIds).orderByDesc(AiKnowledgeSegment::getId));
    }

    default void updateRetrievalCountByIds(List<Long> segmentIds){
        update(new LambdaUpdateWrapper<AiKnowledgeSegment>()
                .setSql("retrieval_count = retrieval_count + 1")
                .in(AiKnowledgeSegment::getId, segmentIds));
    }

}
