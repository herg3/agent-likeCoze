package com.szb.agent.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.szb.agent.admin.common.enums.CommonStatusEnum;
import com.szb.agent.admin.common.mybatis.BaseMapperX;
import com.szb.agent.admin.common.mybatis.LambdaQueryWrapperX;
import com.szb.agent.admin.common.pojo.PageResult;
import com.szb.agent.admin.controller.admin.vo.AiChatRolePageReqVO;
import com.szb.agent.admin.domain.AiChatRole;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

@Mapper
public interface AiChatRoleMapper extends BaseMapperX<AiChatRole> {
    default PageResult<AiChatRole> selectPage(AiChatRolePageReqVO reqVO) {
        return selectPage(reqVO, new LambdaQueryWrapperX<AiChatRole>()
                .likeIfPresent(AiChatRole::getName, reqVO.getName())
                .eqIfPresent(AiChatRole::getCategory, reqVO.getCategory())
                .eqIfPresent(AiChatRole::getPublicStatus, reqVO.getPublicStatus())
                .orderByAsc(AiChatRole::getSort));
    }

    default PageResult<AiChatRole> selectPageByMy(AiChatRolePageReqVO reqVO,Long userId) {
        return selectPage(reqVO, new LambdaQueryWrapperX<AiChatRole>()
                .likeIfPresent(AiChatRole::getName, reqVO.getName())
                .eqIfPresent(AiChatRole::getCategory, reqVO.getCategory())
                .eq(Boolean.TRUE.equals(reqVO.getPublicStatus()),AiChatRole::getPublicStatus,reqVO.getPublicStatus())
                .eq(Boolean.FALSE.equals(reqVO.getPublicStatus()), AiChatRole::getStatus, CommonStatusEnum.ENABLE.getStatus())
                .eqIfPresent(AiChatRole::getPublicStatus, reqVO.getPublicStatus())
                .orderByAsc(AiChatRole::getSort));
    }
    default List<AiChatRole> selectListGroupByCategory(Integer status) {
        return selectList(new LambdaQueryWrapperX<AiChatRole>()
                .select(AiChatRole::getCategory)
                .eq(AiChatRole::getStatus, status)
                .groupBy(AiChatRole::getCategory));
    }

    default List<AiChatRole> selectListByName(String name) {
        return selectList(new LambdaQueryWrapperX<AiChatRole>()
                .likeIfPresent(AiChatRole::getName, name)
                .orderByAsc(AiChatRole::getSort));
    }

}
