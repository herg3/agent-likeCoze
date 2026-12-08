package com.szb.agent.admin.mapper;

import com.szb.agent.admin.common.mybatis.BaseMapperX;
import com.szb.agent.admin.common.mybatis.LambdaQueryWrapperX;
import com.szb.agent.admin.common.pojo.PageResult;
import com.szb.agent.admin.controller.admin.vo.AiKnowledgePageReqVO;
import com.szb.agent.admin.domain.AiKnowledge;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;
@Mapper
public interface AiKnowledgeMapper extends BaseMapperX<AiKnowledge> {

    default PageResult<AiKnowledge> selectByPage(AiKnowledgePageReqVO reqVO) {

        return selectPage(reqVO,new LambdaQueryWrapperX<AiKnowledge>()
                .likeIfPresent(AiKnowledge::getName,reqVO.getName())
                .eqIfPresent(AiKnowledge::getStatus,reqVO.getStatus())
                .orderByDesc(AiKnowledge::getCreateTime)
        );
    }

    default List<AiKnowledge> selectListByStatus(Integer status){
        return selectList(new LambdaQueryWrapperX<AiKnowledge>()
                .eq(AiKnowledge::getStatus, status)
        );
    }



}
