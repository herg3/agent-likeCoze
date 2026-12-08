package com.szb.agent.admin.service.impl;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.szb.agent.admin.common.mybatis.LambdaQueryWrapperX;
import com.szb.agent.admin.common.pojo.PageResult;
import com.szb.agent.admin.common.util.collection.CollectionUtils;
import com.szb.agent.admin.controller.admin.vo.AiChatConversationPageReqVO;
import com.szb.agent.admin.domain.AiChatConversation;
import com.szb.agent.admin.domain.AiChatMessage;
import com.szb.agent.admin.mapper.AiChatConversationMapper;
import com.szb.agent.admin.service.plan.AiChatConversationService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.List;

import static com.szb.agent.admin.common.constants.ErrorCodeConstants.CHAT_CONVERSATION_NOT_EXISTS;
import static com.szb.agent.admin.common.exception.util.ServiceExceptionUtil.exception;

@Service
public class AiChatConversationServiceImpl implements AiChatConversationService {
    @Resource
    private AiChatConversationMapper aiChatConversationMapper;
    @Override
    public Long createChatConversationMy(AiChatConversation createReqVO, Long userId) {
        if (createReqVO.getCode() == null) {
            createReqVO.setCode(IdUtil.getSnowflakeNextIdStr());
        }
        createReqVO.setUserId(userId);
        if (createReqVO.getPinned() == null) {
            createReqVO.setPinned(false);
        }
        createReqVO.setTitle(StrUtil.blankToDefault(createReqVO.getTitle(), AiChatConversation.TITLE_DEFAULT));
        aiChatConversationMapper.insert(createReqVO);
        return createReqVO.getId();
    }


    @Override
    public void updateChatConversationMy(AiChatConversation updateReqVO, Long userId) {
//  校验要更新的会话在数据库中是否存在并返回原会话实体对象
        AiChatConversation conversation = validateChatConversationExists(updateReqVO.getId());
        //  校验当前操作人是否是该会话的拥有者，若不是则不允许修改
        if (ObjectUtil.notEqual(conversation.getUserId(), userId)) {
            //  抛出会话不存在的异常
            throw exception(CHAT_CONVERSATION_NOT_EXISTS);
        }
        //  更新数据库中该条聊天会话的字段记录
        aiChatConversationMapper.selectById(userId);
    }

    @Override
    public List<AiChatConversation> getChatConversationListByUserId(Long userId) {
        return aiChatConversationMapper.selectListByUserId(userId);
    }

    @Override
    public AiChatConversation getChatConversation(Long id) {
        return aiChatConversationMapper.selectById(id);
    }

    @Override
    public void deleteChatConversationMy(Long id, Long userId) {
        AiChatConversation conversation = validateChatConversationExists(id);
        //  校验该会话是否属于当前操作的用户
        if (ObjectUtil.notEqual(conversation.getUserId(), userId)) {
            //  抛出会话不存在的权限/数据异常
            throw exception(CHAT_CONVERSATION_NOT_EXISTS);
        }

        //  在数据库中根据主键删除该聊天会话记录
        aiChatConversationMapper.deleteById(id);
    }

    @Override
    public void deleteChatConversationByAdmin(Long id) {
        //  管理员删除会话：首先校验会话是否存在
        validateChatConversationExists(id);
        // [comment] 删除当前会话记录
        aiChatConversationMapper.deleteById(id);
    }

    @Override
    public AiChatConversation validateChatConversationExists(Long id) {
        //  根据主键 ID 查询会话记录
        AiChatConversation conversation = aiChatConversationMapper.selectById(id);
        //  如果查询不到，说明该会话不存在
        if (conversation == null) {
            //  抛出会话不存在异常
            throw exception(CHAT_CONVERSATION_NOT_EXISTS);
        }
        //  返回查询到的会话实体
        return conversation;
    }

    @Override
    public void deleteChatConversationMyByUnpinned(Long userId) {
        //  构造条件查询器获取当前用户所有未被置顶的会话列表
        List<AiChatConversation> list = aiChatConversationMapper.selectList(new LambdaQueryWrapper<AiChatConversation>()
                .eq(AiChatConversation::getUserId, userId)
                .eq(AiChatConversation::getPinned, false));
        //  如果未置顶的会话列表为空，直接返回不执行后续删除
        if (CollUtil.isEmpty(list)) {
            //  直接结束执行
            return;

        }
        List<Long> ids = CollectionUtils.convertList(list, AiChatConversation::getId);
        aiChatConversationMapper.deleteByIds(ids);
    }

    @Override
    public PageResult<AiChatConversation> getChatConversationPage(AiChatConversationPageReqVO pageReqVO) {
        return aiChatConversationMapper.selectAiConversationPage(pageReqVO);
    }
}
