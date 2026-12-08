package com.szb.agent.admin.controller.app;

import com.szb.agent.admin.common.pojo.CommonResult;
import com.szb.agent.admin.common.util.SecurityFrameworkUtils;
import com.szb.agent.admin.common.util.object.BeanUtils;
import com.szb.agent.admin.controller.admin.vo.AiChatConversationRespVO;
import com.szb.agent.admin.controller.app.vo.ChatConversationCreateReqVO;
import com.szb.agent.admin.controller.app.vo.ChatConversationRespVO;
import com.szb.agent.admin.controller.app.vo.ChatConversationUpdatePinnedReqVO;
import com.szb.agent.admin.controller.app.vo.ChatConversationUpdateTitleReqVO;
import com.szb.agent.admin.domain.AiChatConversation;
import com.szb.agent.admin.service.plan.AiChatConversationService;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.List;

@RestController
@RequestMapping("/chat/conversation")
public class AppConversationController {
    @Resource
    private AiChatConversationService aiChatConversationService;

    @GetMapping("/list")
    public Mono<CommonResult<List<ChatConversationRespVO>>> getConversationList(){
        return SecurityFrameworkUtils.getLoginUser()
                .map(userId->{
                    List<AiChatConversation>list = aiChatConversationService.getChatConversationListByUserId(userId);
                    return CommonResult.success(BeanUtils.toBean(list,ChatConversationRespVO.class));
                }).defaultIfEmpty(( CommonResult.error(401,"请登录")));
    }

    /**
     * 创建新会话
     */
    @PostMapping("/create")
    public Mono<CommonResult<Long>> createConversation(@Valid @RequestBody ChatConversationCreateReqVO createReqVO) {
        return SecurityFrameworkUtils.getLoginUser()
                .map(userId -> {
                    AiChatConversation conversation = BeanUtils.toBean(createReqVO, AiChatConversation.class);
                    Long id = aiChatConversationService.createChatConversationMy(conversation, userId);
                    return CommonResult.success(id);
                })
                .defaultIfEmpty(CommonResult.error(401, "请先登录"));
    }

    /**
     * 获取指定会话详情
     */
    @GetMapping("/get")
    public Mono<CommonResult<ChatConversationRespVO>> getConversationDetail(@RequestParam("id") Long id) {
        return Mono.fromCallable(() -> {
            AiChatConversation conversation = aiChatConversationService.getChatConversation(id);
            if (conversation == null) {
                return CommonResult.<ChatConversationRespVO>success(null);
            }
            return CommonResult.success(BeanUtils.toBean(conversation, ChatConversationRespVO.class));
        });
    }

    /**
     * 更新会话标题
     */
    @PutMapping("/update-title")
    public Mono<CommonResult<Boolean>> updateConversationTitle(@Valid @RequestBody ChatConversationUpdateTitleReqVO updateReqVO) {
        return SecurityFrameworkUtils.getLoginUser()
                .map(userId -> {
                    AiChatConversation conversation = BeanUtils.toBean(updateReqVO, AiChatConversation.class);
                    aiChatConversationService.updateChatConversationMy(conversation, userId);
                    return CommonResult.success(true);
                })
                .defaultIfEmpty(CommonResult.error(401, "请先登录"));
    }

    /**
     * 更新会话置顶状态
     */
    @PutMapping("/update-pinned")
    public Mono<CommonResult<Boolean>> updateConversationPinned(@Valid @RequestBody ChatConversationUpdatePinnedReqVO updateReqVO) {
        return SecurityFrameworkUtils.getLoginUser()
                .map(userId -> {
                    AiChatConversation conversation = BeanUtils.toBean(updateReqVO, AiChatConversation.class);
                    aiChatConversationService.updateChatConversationMy(conversation, userId);
                    return CommonResult.success(true);
                })
                .defaultIfEmpty(CommonResult.error(401, "请先登录"));
    }

    /**
     * 删除指定会话
     */
    @DeleteMapping("/delete")
    public Mono<CommonResult<Boolean>> deleteConversation(@RequestParam("id") Long id) {
        return SecurityFrameworkUtils.getLoginUser()
                .map(userId -> {
                    aiChatConversationService.deleteChatConversationMy(id, userId);
                    return CommonResult.success(true);
                })
                .defaultIfEmpty(CommonResult.error(401, "请先登录"));
    }

}
