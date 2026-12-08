package com.szb.agent.admin.service.impl;

import cn.hutool.core.util.IdUtil;
import com.szb.agent.admin.common.pojo.PageResult;
import com.szb.agent.admin.common.util.object.BeanUtils;
import com.szb.agent.admin.controller.admin.vo.AiKnowledgePageReqVO;
import com.szb.agent.admin.controller.admin.vo.AiKnowledgeSaveReqVO;
import com.szb.agent.admin.domain.AiKnowledge;
import com.szb.agent.admin.domain.AiModel;
import com.szb.agent.admin.mapper.AiKnowledgeMapper;
import com.szb.agent.admin.service.plan.AiModelService;
import com.szb.agent.admin.service.plan.AiknowledgeService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.List;

import static com.szb.agent.admin.common.constants.ErrorCodeConstants.KNOWLEDGE_NOT_EXISTS;
import static com.szb.agent.admin.common.exception.util.ServiceExceptionUtil.exception;

@Service
public class AiKnowledgeServiceImpl implements AiknowledgeService {

    @Resource
    private AiKnowledgeMapper aiKnowledgeMapper;

    @Resource
    private AiModelService aiModelService;
    @Override
    public Long createKnowledge(AiKnowledgeSaveReqVO createReqVO) {
        //  调用 modelService 的 validateModel 方法来验证传入的嵌入模型 ID 并且获取对应的 AI 模型对象
        AiModel aiModel = aiModelService.validateModel(createReqVO.getEmbeddingModelId());
        //  使用 BeanUtils 将保存请求参数转换为 AiKnowledge 实例对象，并通过链式调用设置编码与模型属性
        AiKnowledge aiKnowledge = BeanUtils.toBean(createReqVO, AiKnowledge.class);
        //  使用 Hutool 的 IdUtil 生成雪花算法唯一 ID 字符串作为知识库的编码
        aiKnowledge.setCode(IdUtil.getSnowflakeNextIdStr()).setEmbeddingModel(aiModel.getModel());
        //  设置知识库对应的向量化/嵌入模型标识
        aiKnowledgeMapper.insert(aiKnowledge);
        return aiKnowledge.getId();

    }

    @Override
    public void updateKnowledge(AiKnowledgeSaveReqVO updateReqVO) {
        //  调用 validateKnowledgeExists 方法校验当前待更新的知识库 ID 对应的记录是否存在，并获取旧的知识库实体对象
        AiKnowledge oldKnowledge = validateKnowledgeExists(updateReqVO.getId());
        //  调用 modelService 的 validateModel 方法验证待更新的嵌入模型 ID，并获取对应的 AI 模型对象
        AiModel model = aiModelService.validateModel(updateReqVO.getEmbeddingModelId());

        //  使用 BeanUtils 将更新请求参数转换为 AiKnowledge 实例对象，并通过链式调用设置模型属性
        AiKnowledge updateObj = BeanUtils.toBean(updateReqVO, AiKnowledge.class)
                //  从验证通过的模型配置中获取实际模型标志，并设置到待更新的知识库实体中
                .setEmbeddingModel(model.getModel());
        //  调用 knowledgeMapper 的 updateById 方法，根据主键 ID 更新数据库中的知识库记录
        aiKnowledgeMapper.updateById(updateObj);
    }

    @Override
    public void deleteKnowledge(Long id) {
//  调用 validateKnowledgeExists 方法校验待删除的知识库在数据库中是否存在
        validateKnowledgeExists(id);  //  调用 knowledgeMapper 的 deleteById 方法，在最后根据主键 ID 删除该知识库的基本信息记录
        // 特殊：知识库需要最后删除，不然相关的配置会找不到
        aiKnowledgeMapper.deleteById(id);
    }

    @Override
    public AiKnowledge getKnowledge(Long id) {
        return aiKnowledgeMapper.selectById(id);
    }

    @Override
    public AiKnowledge validateKnowledgeExists(Long id) {
        AiKnowledge aiKnowledge = aiKnowledgeMapper.selectById(id);
        if(aiKnowledge == null){
            throw exception(KNOWLEDGE_NOT_EXISTS);
        }
        return aiKnowledge;
    }

    @Override
    public PageResult<AiKnowledge> getKnowledgePage(AiKnowledgePageReqVO pageReqVO) {
        return aiKnowledgeMapper.selectByPage(pageReqVO);
    }

    @Override
    public List<AiKnowledge> getKnowledgeSimpleListByStatus(Integer status) {
        return aiKnowledgeMapper.selectListByStatus(status);
    }
}
