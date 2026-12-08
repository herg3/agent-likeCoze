package com.szb.agent.admin.service.impl;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.ObjUtil;
import com.szb.agent.admin.common.enums.CommonStatusEnum;
import com.szb.agent.admin.common.pojo.PageResult;
import com.szb.agent.admin.common.util.object.BeanUtils;
import com.szb.agent.admin.controller.admin.vo.*;
import com.szb.agent.admin.domain.AiKnowledge;
import com.szb.agent.admin.domain.AiKnowledgeDocument;
import com.szb.agent.admin.domain.AiKnowledgeSegment;
import com.szb.agent.admin.mapper.AiKnowledgeDocumentMapper;
import com.szb.agent.admin.mapper.AiKnowledgeMapper;
import com.szb.agent.admin.service.plan.AiKnowledgeDocumentService;
import com.szb.agent.admin.service.plan.AiKnowledgeSegmentService;
import com.szb.agent.admin.service.plan.AiknowledgeService;
import com.szb.agent.admin.util.DocumentReaderUtils;
import jakarta.annotation.Resource;
import jakarta.validation.constraints.NotNull;
import org.springframework.ai.document.DocumentReader;
import org.springframework.ai.tokenizer.TokenCountEstimator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static com.szb.agent.admin.common.constants.ErrorCodeConstants.KNOWLEDGE_DOCUMENT_NOT_EXISTS;
import static com.szb.agent.admin.common.constants.ErrorCodeConstants.KNOWLEDGE_NOT_EXISTS;
import static com.szb.agent.admin.common.exception.util.ServiceExceptionUtil.exception;
import static com.szb.agent.admin.common.util.collection.CollectionUtils.convertList;

@Service
public class AiKnowledgeDocumentServiceImpl implements AiKnowledgeDocumentService {
    @Resource
    private AiKnowledgeDocumentMapper aiKnowledgeDocumentMapper;

    @Resource
    private AiKnowledgeMapper aiKnowledgeMapper;

    @Resource
    private TokenCountEstimator tokenCountEstimator;
    @Autowired
    private AiknowledgeService aiknowledgeService;

    @Resource
    private AiKnowledgeSegmentService aiKnowledgeSegmentService;

    @Override
    public Long createKnowledgeDocument(AiKnowledgeDocumentCreateReqVO createReqVO) {
        validateKnowledgeExists(createReqVO.getKnowledgeId());

        String documentText = readUrl(createReqVO.getUrl());
        String context = cleanGarbageText(documentText);
        AiKnowledgeDocument aiKnowledgeDocument = BeanUtils.toBean(createReqVO,AiKnowledgeDocument.class)
                .setCode(IdUtil.getSnowflakeNextIdStr())
                .setContent(context)
                .setTokens(tokenCountEstimator.estimate(context))
                .setStatus(CommonStatusEnum.ENABLE.getStatus());

        aiKnowledgeDocumentMapper.insert(aiKnowledgeDocument);
        aiKnowledgeSegmentService.createKnowledgeSegmentBySplitContentAsync(aiKnowledgeDocument.getId(), context);
      return aiKnowledgeDocument.getId();
    }

    private String cleanGarbageText(String documentText) {
        if(documentText==null){
            return null;
        }
        return documentText.replace("shabi","");
    }

    private void validateKnowledgeExists(@NotNull(message = "知识库编号不能为空") Long knowledgeId) {
        AiKnowledge aiKnowledge = aiKnowledgeMapper.selectById(knowledgeId);
        if(aiKnowledge==null){
            throw exception(KNOWLEDGE_NOT_EXISTS );
        }
    }

    @Override
    public List<Long> createKnowledgeDocumentList(AiKnowledgeDocumentCreateListReqVO createListReqVO) {
        aiknowledgeService.validateKnowledgeExists(createListReqVO.getKnowledgeId());
        List<String>contents = convertList(createListReqVO.getList(),
                document -> cleanGarbageText(readUrl(document.getUrl())));
        List<AiKnowledgeDocument> documents=new ArrayList<>(createListReqVO.getList().size());
        for(int i =0;i<createListReqVO.getList().size();i++){
            AiKnowledgeDocumentCreateListReqVO.Document documentVo=createListReqVO.getList().get(i);
            String content = contents.get(i);
            documents.add(BeanUtils.toBean(documentVo, AiKnowledgeDocument.class)
                    .setCode(IdUtil.getSnowflakeNextIdStr())
                    .setContent(content)
                    .setTokens(tokenCountEstimator.estimate(content))
                    .setStatus(CommonStatusEnum.ENABLE.getStatus()));
        }
        aiKnowledgeDocumentMapper.insertBatch(documents);

        documents.forEach(document->{
            aiKnowledgeSegmentService.createKnowledgeSegmentBySplitContentAsync(document.getId(), document.getContent());


        });
        return  convertList(documents,AiKnowledgeDocument::getId);



    }

    @Override
    public PageResult<AiKnowledgeDocument> getKnowledgeDocumentPage(AiKnowledgeDocumentPageReqVO pageReqVO) {
        return aiKnowledgeDocumentMapper.selectPage(pageReqVO);
    }
    @Override
    public AiKnowledgeDocument getKnowledgeDocument(Long id) {
        return aiKnowledgeDocumentMapper.selectById(id);
    }

    @Override
    public void updateKnowledgeDocument(AiKnowledgeDocumentUpdateReqVO reqVO) {

        //  校验需要更新的文档是否存在，若不存在则抛出异常，存在则获取其旧的文档信息
        AiKnowledgeDocument oldDocument = validateKnowledgeDocumentExists(reqVO.getId());

        //  将更新请求对象转换为文档实体对象
        AiKnowledgeDocument document = BeanUtils.toBean(reqVO, AiKnowledgeDocument.class);
        //  根据主键 ID 更新数据库中的文档信息
        aiKnowledgeDocumentMapper.updateById(document);
        //  判断切片最大 Tokens 是否发生变化
        boolean tokenChanged = reqVO.getSegmentMaxTokens() != null
                && ObjUtil.notEqual(reqVO.getSegmentMaxTokens(), oldDocument.getSegmentMaxTokens());
        //  判断切片策略是否发生变化
        boolean strategyChanged = reqVO.getSplitStrategy() != null
                && ObjUtil.notEqual(reqVO.getSplitStrategy(), oldDocument.getSplitStrategy());
        //  如果旧文档处于启用状态，并且最大 tokens 或切片策略发生了变化，则需要重新对段落进行切片索引
        if (CommonStatusEnum.isEnable(oldDocument.getStatus()) && (tokenChanged || strategyChanged)) {
            //  删除该文档关联的旧的段落切片
           aiKnowledgeSegmentService.deleteKnowledgeSegmentByDocumentId(document.getId());
            //  异步重新对该文档的内容进行切片并入库
            aiKnowledgeSegmentService.createKnowledgeSegmentBySplitContentAsync(reqVO.getId(), oldDocument.getContent());
        }
    }

    @Override
    public void updateKnowledgeDocumentStatus(AiKnowledgeDocumentUpdateStatusReqVO reqVO) {
        //  校验需要更新状态 of 文档是否存在，若不存在抛出异常，并返回当前文档实体
        AiKnowledgeDocument document = validateKnowledgeDocumentExists(reqVO.getId());

        //  更新文档在数据库中的启用/禁用状态
        aiKnowledgeDocumentMapper.updateById(new AiKnowledgeDocument());
               // .setId(reqVO.getId()).setStatus(reqVO.getStatus()));

        //  判断更新后的状态是否为启用状态
        if(CommonStatusEnum.isEnable(reqVO.getStatus())) {
            //  若启用，则异步重新生成文档的段落切片
          aiKnowledgeSegmentService.createKnowledgeSegmentBySplitContentAsync(reqVO.getId(), document.getContent());
        } else {
            //  若禁用，则删除该文档关联的所有段落切片
            aiKnowledgeSegmentService.deleteKnowledgeSegmentByDocumentId(reqVO.getId());
        }
    }

    @Override
    public void deleteKnowledgeDocument(Long id) {
        //  校验待删除的文档是否存在
        validateKnowledgeDocumentExists(id);

        //  从数据库中物理或逻辑删除对应的文档记录
       aiKnowledgeDocumentMapper.deleteById(id);

        //  级联删除该文档关联的所有段落切片

    }

    @Override
    public void deleteKnowledgeDocumentByKnowledgeId(Long knowledgeId) {
        //  根据知识库 ID 查询该知识库下的所有文档列表
        List<AiKnowledgeDocument> documents = aiKnowledgeDocumentMapper.selectListByKnowledgeId(knowledgeId);
        //  判断查询出的文档列表是否为空
        if (CollUtil.isEmpty(documents)) {
            //  若为空，直接返回，不做后续处理
            return;
        }

        //  循环遍历每一个文档对象
        for (AiKnowledgeDocument document : documents) {
            //  调用删除文档方法，删除该文档及其对应的切片
            deleteKnowledgeDocument(document.getId());
        }
    }
    @Override
    public AiKnowledgeDocument validateKnowledgeDocumentExists(Long id) {

        //  根据文档 ID 查询文档实体
        AiKnowledgeDocument knowledgeDocument = aiKnowledgeDocumentMapper.selectById(id);
        //  判断查询出的文档实体是否为空
        if (knowledgeDocument == null) {
            //  若为空，则抛出文档不存在的业务异常
            throw exception(KNOWLEDGE_DOCUMENT_NOT_EXISTS);
        }
        //  返回查询到的文档对象
        return knowledgeDocument;
    }

    @Override
    public String readUrl(String url) {
        return  DocumentReaderUtils.readUrl(url);
    }

    @Override
    public List<AiKnowledgeDocument> getKnowledgeDocumentList(Collection<Long> ids) {
        return List.of();
    }

    @Override
    public List<AiKnowledgeDocument> getKnowledgeDocumentListByKnowledgeId(Long knowledgeId) {
        return aiKnowledgeDocumentMapper.selectListByKnowledgeId(knowledgeId);
    }
}
