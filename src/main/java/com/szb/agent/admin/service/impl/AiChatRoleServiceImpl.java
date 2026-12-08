package com.szb.agent.admin.service.impl;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.StrUtil;
import com.szb.agent.admin.common.enums.CommonStatusEnum;
import com.szb.agent.admin.common.pojo.PageResult;
import com.szb.agent.admin.common.util.object.BeanUtils;
import com.szb.agent.admin.common.util.object.ObjectUtils;
import com.szb.agent.admin.controller.admin.vo.AiChatRolePageReqVO;
import com.szb.agent.admin.controller.admin.vo.AiChatRoleSaveReqVO;
import com.szb.agent.admin.domain.AiChatRole;
import com.szb.agent.admin.domain.AiKnowledge;
import com.szb.agent.admin.mapper.AiChatRoleMapper;
import com.szb.agent.admin.service.plan.AiChatRoleService;
import com.szb.agent.admin.service.plan.AiToolService;
import com.szb.agent.admin.service.plan.AiknowledgeService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.util.Collection;
import java.util.Collections;
import java.util.List;

import static com.szb.agent.admin.common.constants.ErrorCodeConstants.CHAT_ROLE_NOT_EXISTS;
import static com.szb.agent.admin.common.exception.util.ServiceExceptionUtil.exception;
import static com.szb.agent.admin.common.util.collection.CollectionUtils.convertList;

@Service
public class AiChatRoleServiceImpl implements AiChatRoleService {

    @Resource
    private AiChatRoleMapper aiChatRoleMapper;

    @Resource
    private AiknowledgeService aiknowledgeService;

    @Resource
    private AiToolService aiToolService;

    //todo 需要tool工具
    @Override
    public Long createChatRole(AiChatRoleSaveReqVO createReqVO) {
        validateDocument(createReqVO.getKnowledgeIds());
        vaildateTools(createReqVO.getToolIds());
        AiChatRole aiChatRole = BeanUtils.toBean(createReqVO, AiChatRole.class).setId(IdUtil.getSnowflakeNextId());
        aiChatRoleMapper.insert(aiChatRole);
        return aiChatRole.getId();
    }

    private void vaildateTools(List<Long> toolIds) {
        if(CollUtil.isEmpty(toolIds)){
            return ;
        }
        toolIds.forEach(aiToolService::validateToolExists);
    }

    private void validateDocument(List<Long> knowledgeIds) {
        if(CollectionUtils.isEmpty(knowledgeIds)){
            return ;
        }
        for(Long knowledgeId : knowledgeIds)
        aiknowledgeService.validateKnowledgeExists(knowledgeId);
    }

    @Override
    public Long createMyChatRole(AiChatRoleSaveReqVO createReqVO, Long userId) {
        validateDocument(createReqVO.getKnowledgeIds());
        vaildateTools(createReqVO.getToolIds());
        AiChatRole aiChatRole = BeanUtils.toBean(createReqVO, AiChatRole.class).setId(IdUtil.getSnowflakeNextId()).setUserId(userId).setStatus(CommonStatusEnum.ENABLE.getStatus());
        aiChatRoleMapper.insert(aiChatRole);
        return aiChatRole.getId();
    }

    @Override
    public void updateChatRole(AiChatRoleSaveReqVO updateReqVO) {
        vaildateChatRoleExist(updateReqVO.getId());
        vaildateTools(updateReqVO.getToolIds());
       AiChatRole updateObj=BeanUtils.toBean(updateReqVO,AiChatRole.class);
       aiChatRoleMapper.updateById(updateObj);

    }

    private AiChatRole vaildateChatRoleExist(Long id) {
        AiChatRole chatRole = aiChatRoleMapper.selectById(id);
        if(chatRole==null){
            throw exception(CHAT_ROLE_NOT_EXISTS);
        }
        return chatRole;

    }

    @Override
    public void updateMyChatRole(AiChatRoleSaveReqVO updateReqVO, Long userId) {
        AiChatRole aiChatRole = vaildateChatRoleExist(updateReqVO.getId());

        vaildateTools(updateReqVO.getToolIds());
        if (ObjectUtil.notEqual(aiChatRole.getUserId(), userId)) {
            //  若用户编号不匹配，则说明角色不存在或者无权修改，抛出角色不存在的业务异常
            throw exception(CHAT_ROLE_NOT_EXISTS);
        }
        AiChatRole updateObj=BeanUtils.toBean(updateReqVO,AiChatRole.class).setUserId(userId);
        aiChatRoleMapper.updateById(updateObj);
    }

    @Override
    public void deleteChatRole(Long id) {
//  校验欲删除的角色 ID 对应的聊天角色是否存在，不存在则抛出异常
        validateChatRoleExists(id);
        //  调用 Mapper 的 deleteById 方法根据主键 ID 删除数据库中的聊天角色记录
        aiChatRoleMapper.deleteById(id);
    }

    private AiChatRole validateChatRoleExists(Long id) {
        //  根据角色 ID 调用 Mapper 从数据库中查询对应的聊天角色记录
        AiChatRole chatRole = aiChatRoleMapper.selectById(id);
        //  判断查询出来的聊天角色记录是否为 null
        if (chatRole == null) {
            //  如果聊天角色不存在，则抛出聊天角色不存在的业务异常
            throw exception(CHAT_ROLE_NOT_EXISTS);
        }
        //  返回查询到且确定存在的聊天角色对象
        return chatRole;
    }
/*deleteChatRoleMy 是个人入口的删除：先校验存在，再校验归属——记录里的创建者 id 必须等于当前登录用户 id，不相等就统一抛"角色不存在"。这是防越权的双重设计：一防删别人的数据，二防探测别人的数据（错误信息不泄露资源存在性）*/
    @Override
    public void deleteChatRoleMy(Long id, Long userId) {
        //  校验要删除的角色 ID 对应的聊天角色是否存在，并获取对应的聊天角色对象
        AiChatRole chatRole = validateChatRoleExists(id);
        //  判断该聊天角色的创建用户 ID 是否与当前登录的用户 ID 不相等
        if (ObjectUtil.notEqual(chatRole.getUserId(), userId)) {
            //  如果不相等，说明该角色不存在或无权操作，抛出角色不存在的业务异常
            throw exception(CHAT_ROLE_NOT_EXISTS);
        }
        //  调用 Mapper 的 deleteById 方法根据主键 ID 从数据库中删除该聊天角色记录
        aiChatRoleMapper.deleteById(id);


    }

    @Override
    public AiChatRole getChatRole(Long id) {
        //  调用 Mapper 的 selectById 方法根据聊天角色的主键 ID 查询对应的记录并直接返回
        return aiChatRoleMapper.selectById(id);
    }

    @Override
    public List<AiChatRole> getChatRoleList(Collection<Long> ids) {
        //  判断传入的角色 ID 集合是否为空（包括 null 和空集合）
        if (CollUtil.isEmpty(ids)) {
            //  若 ID 集合为空，则直接返回空列表，避免执行数据库的 in 查询
            return Collections.emptyList();
        }
        //  调用 Mapper 的 selectByIds 方法批量查询对应 ID 列表的聊天角色集合并返回
        return aiChatRoleMapper.selectByIds(ids);
    }

    @Override
    public AiChatRole validateChatRole(Long id) {
        AiChatRole aiChatRole = aiChatRoleMapper.selectById(id);
        if(aiChatRole==null){
            throw exception(CHAT_ROLE_NOT_EXISTS);
        }
        return aiChatRole;

    }

    @Override
    public PageResult<AiChatRole> getChatRolePage(AiChatRolePageReqVO pageReqVO) {
        return aiChatRoleMapper.selectPage(pageReqVO);
    }

    @Override
    public PageResult<AiChatRole> getChatRoleMyPage(AiChatRolePageReqVO pageReqVO, Long userId) {
        //  调用 Mapper 的 selectPageByMy 方法，传入分页请求和当前用户 ID 以查询该用户所属的角色分页结果并返回
        return aiChatRoleMapper.selectPageByMy(pageReqVO, userId);
    }

    @Override
    public List<String> getChatRoleCategoryList() {
        //  调用 Mapper 的 selectListGroupByCategory 方法，查询出所有启用状态的角色列表
        List<AiChatRole> list = aiChatRoleMapper.selectListGroupByCategory(CommonStatusEnum.ENABLE.getStatus());
        //  将查询出的角色列表转换为分类名称字符串列表，提取 category 字段
        return convertList(list, AiChatRole::getCategory,
                //  过滤掉对象为 null 或分类字段为空白字符的数据
                role -> role != null && StrUtil.isNotBlank(role.getCategory()));
    }

    @Override
    public List<AiChatRole> getChatRoleListByName(String name) {

        //  调用 Mapper 的 selectListByName 方法，根据角色名称模糊或精确匹配查询聊天角色列表并返回
        return aiChatRoleMapper.selectListByName(name);
    }
}
