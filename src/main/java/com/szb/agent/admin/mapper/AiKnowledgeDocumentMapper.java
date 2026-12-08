package com.szb.agent.admin.mapper;

import com.szb.agent.admin.common.mybatis.BaseMapperX;
import com.szb.agent.admin.common.mybatis.LambdaQueryWrapperX;
import com.szb.agent.admin.common.pojo.PageResult;
import com.szb.agent.admin.controller.admin.vo.AiKnowledgeDocumentPageReqVO;
import com.szb.agent.admin.controller.admin.vo.AiKnowledgePageReqVO;
import com.szb.agent.admin.domain.AiKnowledgeDocument;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

@Mapper
public interface AiKnowledgeDocumentMapper extends BaseMapperX<AiKnowledgeDocument> {

    default PageResult<AiKnowledgeDocument> selectPage(AiKnowledgeDocumentPageReqVO reqVO) {
        return selectPage(reqVO,new LambdaQueryWrapperX<AiKnowledgeDocument>()
                .eqIfPresent(AiKnowledgeDocument::getKnowledgeId,reqVO.getKnowledgeId())
                .likeIfPresent(AiKnowledgeDocument::getName, reqVO.getName())
                .orderByDesc(AiKnowledgeDocument::getId));

    }
    default List<AiKnowledgeDocument> selectListByKnowledgeId(Long knowledgeId) {
        return selectList(AiKnowledgeDocument::getKnowledgeId, knowledgeId);
    }
}
