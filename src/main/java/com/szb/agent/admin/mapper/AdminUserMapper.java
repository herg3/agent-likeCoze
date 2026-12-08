package com.szb.agent.admin.mapper;

import com.szb.agent.admin.common.mybatis.BaseMapperX;
import com.szb.agent.admin.common.mybatis.LambdaQueryWrapperX;
import com.szb.agent.admin.common.pojo.PageResult;
import com.szb.agent.admin.controller.admin.vo.UserPageReqVO;
import com.szb.agent.admin.domain.AdminUser;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface AdminUserMapper extends BaseMapperX<AdminUser> {
    default PageResult<AdminUser> selectPage(UserPageReqVO reqVo){
        return selectPage(reqVo,new LambdaQueryWrapperX<AdminUser>()
                .likeIfPresent(AdminUser::getUsername,reqVo.getUsername())
                .eq(AdminUser::getMobile,reqVo.getMoblie())
                .eqIfPresent(AdminUser::getNickname,reqVo.getNikename()));
    }
}
