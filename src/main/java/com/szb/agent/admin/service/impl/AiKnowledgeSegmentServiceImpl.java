package com.szb.agent.admin.service.impl;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.collection.ListUtil;
import cn.hutool.core.util.ObjUtil;
import cn.hutool.core.util.StrUtil;
import com.alibaba.cloud.ai.dashscope.embedding.DashScopeEmbeddingOptions;
import com.alibaba.cloud.ai.dashscope.rerank.DashScopeRerankOptions;
import com.alibaba.cloud.ai.model.RerankModel;
import com.alibaba.cloud.ai.model.RerankRequest;
import com.alibaba.cloud.ai.model.RerankResponse;
import com.github.yulichang.toolkit.StrUtils;
import com.szb.agent.admin.common.enums.AiDocumentSplitStrategyEnum;
import com.szb.agent.admin.common.enums.AiModelTypeEnum;
import com.szb.agent.admin.common.enums.CommonStatusEnum;
import com.szb.agent.admin.common.pojo.PageResult;
import com.szb.agent.admin.common.util.collection.CollectionUtils;
import com.szb.agent.admin.common.util.object.BeanUtils;
import com.szb.agent.admin.controller.admin.vo.*;
import com.szb.agent.admin.domain.AiKnowledge;
import com.szb.agent.admin.domain.AiKnowledgeDocument;
import com.szb.agent.admin.domain.AiKnowledgeSegment;
import com.szb.agent.admin.domain.AiModel;
import com.szb.agent.admin.mapper.AiKnowledgeDocumentMapper;
import com.szb.agent.admin.mapper.AiKnowledgeMapper;
import com.szb.agent.admin.mapper.AiKnowledgeSegmentMapper;
import com.szb.agent.admin.service.plan.AiModelService;
import com.szb.agent.admin.service.plan.AiKnowledgeDocumentService;
import com.szb.agent.admin.service.plan.AiKnowledgeSegmentService;
import com.szb.agent.admin.service.plan.AiknowledgeService;
import com.szb.agent.admin.splitter.MarkdownQaSplitter;
import com.szb.agent.admin.splitter.SemanticTextSplitter;
import com.szb.agent.admin.util.DocumentReaderUtils;
import jakarta.annotation.Resource;
import jakarta.validation.constraints.NotEmpty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.ai.document.DocumentReader;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.tokenizer.TokenCountEstimator;
import org.springframework.ai.transformer.splitter.TextSplitter;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.reactive.error.DefaultErrorAttributes;
import org.springframework.core.convert.ConversionService;
import org.springframework.stereotype.Service;

import java.util.*;

import static com.baomidou.mybatisplus.extension.ddl.DdlScriptErrorHandler.PrintlnLogErrorHandler.log;
import static com.szb.agent.admin.common.constants.ErrorCodeConstants.KNOWLEDGE_SEGMENT_CONTENT_TOO_LONG;
import static com.szb.agent.admin.common.constants.ErrorCodeConstants.KNOWLEDGE_SEGMENT_NOT_EXISTS;
import static com.szb.agent.admin.common.exception.util.ServiceExceptionUtil.exception;
import static io.netty.handler.codec.http.HttpUtil.setContentLength;
import static org.springframework.ai.vectorstore.SearchRequest.SIMILARITY_THRESHOLD_ACCEPT_ALL;

@Service
public class AiKnowledgeSegmentServiceImpl implements AiKnowledgeSegmentService {
    /**
     * Rerank 在向量检索时，检索数量 * 该系数，目的是为了提升 Rerank 的效果
     */
    private static final Integer RERANK_RETRIEVAL_FACTOR = 4;
    private static final String VECTOR_STORE_METADATA_KNOWLEDGE_ID = "knowledgeId";
    private static final String VECTOR_STORE_METADATA_DOCUMENT_ID = "documentId";
    private static final String VECTOR_STORE_METADATA_SEGMENT_ID = "segmentId";

    private static final Map<String, Class<?>> VECTOR_STORE_METADATA_TYPES = Map.of(
            VECTOR_STORE_METADATA_KNOWLEDGE_ID, String.class,
            VECTOR_STORE_METADATA_DOCUMENT_ID, String.class,
            VECTOR_STORE_METADATA_SEGMENT_ID, String.class);
    private static final Logger log = LoggerFactory.getLogger(AiKnowledgeSegmentServiceImpl.class);

    @Resource
    private AiKnowledgeSegmentMapper aiKnowledgeSegmentMapper;

    @Resource
    private AiModelService aiModelService;

    @Resource
    private AiKnowledgeDocumentService aiKnowledgeDocumentService;

    @Resource
    private AiknowledgeService aiknowledgeService;

    @Resource
    private TokenCountEstimator tokenCountEstimator;
    @Autowired
    private DefaultErrorAttributes errorAttributes;
    @Autowired
    private ConversionService conversionService;

    @Override
    public AiKnowledgeSegment getKnowledgeSegment(Long id) {
        return aiKnowledgeSegmentMapper.selectById(id);
    }

    @Override
    public List<AiKnowledgeSegment> getKnowledgeSegmentList(Collection<Long> ids) {
        if(CollUtil.isEmpty(ids)){
            return Collections.emptyList();
        }
        return aiKnowledgeSegmentMapper.selectBatchIds(ids);
    }

    @Override
    public PageResult<AiKnowledgeSegment> getKnowledgeSegmentPage(AiKnowledgeSegmentPageReqVO pageReqVO) {
        return aiKnowledgeSegmentMapper.selectPage(pageReqVO);
    }

    @Override
    public void createKnowledgeSegmentBySplitContent(Long documentId, String content) {
        //参数校验：先判定文档是否存在
        //知识库是否存在
        //得到模型
       AiKnowledgeDocument document = aiKnowledgeDocumentService.validateKnowledgeDocumentExists(documentId);
       AiKnowledge aiKnowledge = aiknowledgeService.validateKnowledgeExists(document.getKnowledgeId());
       VectorStore vectorStore = getVectorStoreById(aiKnowledge);

       //获取切分策略，如果用户没上传就是默认
        AiDocumentSplitStrategyEnum strategy = AiDocumentSplitStrategyEnum.fromCode(document.getSplitStrategy());

        //根据策略切分内容
       List<Document> documents= splitContentByStrategy(strategy, content, document.getSegmentMaxTokens(), document.getUrl());

       //将切分后的内容保存到数据库，每一条设置好批量插入数据库
        List<Document> validDocuments = CollectionUtils.filterList(documents,
                segment -> StrUtil.isNotEmpty(segment.getText()));
        List<AiKnowledgeSegment> segmentsDoList = CollectionUtils.convertList(validDocuments, segment ->
                new AiKnowledgeSegment()
                        .setKnowledgeId(document.getKnowledgeId())
                        .setDocumentId(documentId)
                        .setContent(segment.getText())
                        .setContentLength(segment.getText().length())
                        .setVectorId(AiKnowledgeSegment.VECTOR_ID_EMPTY)
                        .setTokens(tokenCountEstimator.estimate(segment.getText())));
        aiKnowledgeSegmentMapper.insertBatch(segmentsDoList);

        //插入向量数据库
        for (int i = 0; i < validDocuments.size(); i++) {
            Document seg = validDocuments.get(i);
            AiKnowledgeSegment knowledgeSegment = segmentsDoList.get(i);
            writeVectorStore(vectorStore, knowledgeSegment, seg);
        }



    }

    private List<Document> splitContentByStrategy(AiDocumentSplitStrategyEnum strategy, String content, Integer segmentMaxTokens, String url) {
        if(strategy==AiDocumentSplitStrategyEnum.AUTO){
            //检测文档类型选择对于的切分策略
            strategy= detectDocumentStrategy(content,url);
            
        }
        TextSplitter textSplitter;
        switch(strategy){
            case MARKDOWN_QA :
              textSplitter = new MarkdownQaSplitter(segmentMaxTokens);
              break;
            case SEMANTIC://语义切分
                textSplitter=new SemanticTextSplitter(segmentMaxTokens);
                break;
            case PARAGRAPH:
                textSplitter=new SemanticTextSplitter(segmentMaxTokens,0);
                break;
            case TOKEN:
            default:
                textSplitter =  bulidTokenSpliter(segmentMaxTokens);
                break;
        }
        return textSplitter.apply(Collections.singletonList(new Document(content)));
    }

    private AiDocumentSplitStrategyEnum detectDocumentStrategy(String content, String url) {
        if(StrUtils.isEmpty(content)){
            return AiDocumentSplitStrategyEnum.TOKEN;
        }
        if(isMarkDownQa(content,url)){
            return AiDocumentSplitStrategyEnum.MARKDOWN_QA;
        }
        if(isMarkDownDocument(content,url)){
            return AiDocumentSplitStrategyEnum.SEMANTIC;
        }
        return AiDocumentSplitStrategyEnum.SEMANTIC;
    }

    private boolean isMarkDownDocument(String content, String url) {
        return StrUtil.endWithAnyIgnoreCase(url,"md","markdown");
    }

    //判断是否是问答文档
    private boolean isMarkDownQa(String content, String url) {
        if(StrUtil.isNotEmpty(content)&&url.toLowerCase().endsWith(".md")){
            return false;
        }

      long count =  content.lines().filter(line -> line.trim().startsWith("##")).count();
      if(count<2){
          return false;
      }
      long totalcount=content.lines().count();
      if((double)count/totalcount > 0.1){
          return true;
      }
      return false;
    }

    private TextSplitter bulidTokenSpliter(Integer segmentMaxTokens) {
        return TokenTextSplitter.builder()
                .withChunkSize(segmentMaxTokens)
                .withMinChunkSizeChars(Integer.MAX_VALUE-1)//忽略字符串的截断
                .withMinChunkLengthToEmbed(1)//运行最小有效分段长度
                .withMaxNumChunks(Integer.MAX_VALUE)
                .withKeepSeparator(true)
                .build();
        }

    @Override
    public Long createKnowledgeSegment(AiKnowledgeSegmentSaveReqVO createReqVO) {
        //校验参数，校验传进来切片对于的文档和知识库是否存在
        AiKnowledgeDocument document = aiKnowledgeDocumentService.validateKnowledgeDocumentExists(createReqVO.getDocumentId());
        AiKnowledge aiKnowledge = aiknowledgeService.validateKnowledgeExists(document.getKnowledgeId());

        //判断切片的token数字是否超
        Integer tokens = tokenCountEstimator.estimate(createReqVO.getContent());
        if(tokens > document.getSegmentMaxTokens()){
            throw exception(KNOWLEDGE_SEGMENT_CONTENT_TOO_LONG,tokens,document.getSegmentMaxTokens());
        }
        AiKnowledgeSegment aiKnowledgeSegment = BeanUtils.toBean(createReqVO, AiKnowledgeSegment.class)
                .setKnowledgeId(aiKnowledge.getId())
                .setDocumentId(document.getId())
                .setContentLength(createReqVO.getContent().length())
                .setVectorId(AiKnowledgeSegment.VECTOR_ID_EMPTY)
                .setTokens(tokens);
        aiKnowledgeSegmentMapper.insert(aiKnowledgeSegment);
        //这个document是springai 的document 作为上下文的传递作用
        writeVectorStore(getVectorStoreById(aiKnowledge), aiKnowledgeSegment, new Document(createReqVO.getContent()));

        return aiKnowledgeSegment.getId();
    }

    private VectorStore getVectorStoreById(AiKnowledge aiknowledge) {
        return aiModelService.getOrCreateVectorStore(aiknowledge.getEmbeddingModelId(),VECTOR_STORE_METADATA_TYPES);
    }

    private void writeVectorStore(VectorStore vectorStore, AiKnowledgeSegment aiKnowledgeSegment, Document document) {
        //将该切片的文档id和知识库id写入vectorStore，方便后续查询，这里的document实际是segment
        document.getMetadata().put(VECTOR_STORE_METADATA_KNOWLEDGE_ID, aiKnowledgeSegment.getKnowledgeId());
        document.getMetadata().put(VECTOR_STORE_METADATA_DOCUMENT_ID, aiKnowledgeSegment.getDocumentId());
        document.getMetadata().put(VECTOR_STORE_METADATA_SEGMENT_ID, aiKnowledgeSegment.getId());
        vectorStore.add(List.of(document));
        //add是插入向量数据库的方法在插入的时候会赋值一个id
        aiKnowledgeSegmentMapper.updateById(new AiKnowledgeSegment().setId(aiKnowledgeSegment.getId()).setVectorId(document.getId()));
    }

    @Override
    public void updateKnowledgeSegment(AiKnowledgeSegmentSaveReqVO reqVO) {
       AiKnowledgeSegment oldSegment = vaildateKnowledgeSegmentExists(reqVO.getId());

       AiKnowledge aiKnowledge = aiknowledgeService.getKnowledge(oldSegment.getKnowledgeId());
       VectorStore vectorStore = getVectorStoreById(aiKnowledge);

       deleteVectorStore(vectorStore,oldSegment);
        AiKnowledgeSegment newSegment = BeanUtils.toBean(reqVO, AiKnowledgeSegment.class);
        aiKnowledgeSegmentMapper.updateById(newSegment);

        if(CommonStatusEnum.isEnable(newSegment.getStatus())){
            newSegment.setKnowledgeId(oldSegment.getKnowledgeId()).setDocumentId(oldSegment.getDocumentId());
            writeVectorStore(vectorStore, newSegment, new Document(newSegment.getContent()));
        }


    }

    private void deleteVectorStore(VectorStore vectorStore,AiKnowledgeSegment segment) {
        if(StrUtil.isEmpty(segment.getVectorId())){
            return ;
        }
        aiKnowledgeSegmentMapper.updateById(new AiKnowledgeSegment().setId(segment.getId()).setVectorId(AiKnowledgeSegment.VECTOR_ID_EMPTY));
        vectorStore.delete(List.of(segment.getVectorId()));

    }

    private AiKnowledgeSegment vaildateKnowledgeSegmentExists(Long id) {
        AiKnowledgeSegment aiKnowledgeSegment = aiKnowledgeSegmentMapper.selectById(id);
        if(aiKnowledgeSegment==null){
            throw exception(KNOWLEDGE_SEGMENT_NOT_EXISTS);
        }
       return aiKnowledgeSegment;
    }

    @Override
    public void updateKnowledgeSegmentStatus(AiKnowledgeSegmentUpdateStatusReqVO reqVO) {
        AiKnowledgeSegment oldSegment = vaildateKnowledgeSegmentExists(reqVO.getId());
        AiKnowledge knowledge = aiknowledgeService.getKnowledge(oldSegment.getKnowledgeId());

        VectorStore vectorStore =getVectorStoreById(knowledge);
        aiKnowledgeSegmentMapper.updateById(new AiKnowledgeSegment().setId(oldSegment.getId()).setStatus(reqVO.getStatus()));
        if(CommonStatusEnum.isEnable(reqVO.getStatus())){
            writeVectorStore(vectorStore, oldSegment, new Document(oldSegment.getContent()));
        }else{
            deleteVectorStore(vectorStore, oldSegment);
        }

    }

    @Override
    public void deleteKnowledgeSegment(Long id) {
        AiKnowledgeSegment segment = vaildateKnowledgeSegmentExists(id);
        AiKnowledge knowledge = aiknowledgeService.getKnowledge(segment.getKnowledgeId());
        VectorStore vectorStore=getVectorStoreById(knowledge);
        deleteVectorStore(vectorStore, segment);
        aiKnowledgeSegmentMapper.deleteById(id);
    }

    @Override
    public void reindexKnowledgeSegmentByKnowledgeId(Long knowledgeId) {
        AiKnowledge aiKnowledge = aiknowledgeService.getKnowledge(knowledgeId);
        VectorStore vectorStore = getVectorStoreById(aiKnowledge);
        List<AiKnowledgeSegment> segments = aiKnowledgeSegmentMapper.selectListByKnowledgeAndStatus(knowledgeId,
                        CommonStatusEnum.ENABLE.getStatus());
        if(segments.isEmpty()){
            return;
        }
        for(AiKnowledgeSegment segment : segments){
            deleteVectorStore(vectorStore, segment);
            writeVectorStore(vectorStore, segment, new Document(segment.getContent()));
        }

    }

    @Override
    public void deleteKnowledgeSegmentByDocumentId(Long documentId) {
        List<AiKnowledgeSegment> segments = aiKnowledgeSegmentMapper.selectListByDocumentId(documentId);
        if(segments.isEmpty()){
            return;
        }
        AiKnowledge knowledge = aiknowledgeService.getKnowledge(segments.get(0).getKnowledgeId());
        VectorStore vectorStore = getVectorStoreById(knowledge);
        for(AiKnowledgeSegment segment : segments){
            deleteVectorStore(vectorStore, segment);
            aiKnowledgeSegmentMapper.deleteById(segment.getId());
        }


    }

    @Override
    public List<AiKnowledgeSegmentSearchRespVO> searchKnowledgeSegment(AiKnowledgeSegmentSearchReqVO reqVO) {
        //  校验知识库存在且未删除，避免已删除知识库导致后续空指针
        AiKnowledge knowledge = aiknowledgeService.validateKnowledgeExists(reqVO.getKnowledgeId());
        //检索出相关的片段，但这个片段没有完整的信息，例如片段长度等信息
        List<Document> segments = seachDocument(knowledge,reqVO);
        if(segments.isEmpty()){
            return ListUtil.empty();
        }
        //所以取出片段对应的向量数据库id
        List<String>vectorIds = CollectionUtils.convertList(segments, Document::getId);
        //去数据库检索完整的信息，但这个片段没有检索片段分数这个信息
        List<AiKnowledgeSegment> segmentList = aiKnowledgeSegmentMapper.selectListByVectorId(vectorIds);
        if(segmentList.isEmpty()){
            return ListUtil.empty();
        }
        List<Long> segmentIds = CollectionUtils.convertList(segmentList,AiKnowledgeSegment::getId);
        aiKnowledgeSegmentMapper.updateRetrievalCountByIds(segmentIds);
        //于是从完整信息的片段列表遍历，通过向量数据库id找到对应的不完整片段，然后加上片段分数这个信息，转成响应VO
        List<AiKnowledgeSegmentSearchRespVO> aiKnowledgeSegmentSearchRespVOS = CollectionUtils.convertList(segmentList, segment -> {

            Document document = CollUtil.findOne(segments, doc -> Objects.equals(doc.getId(), segment.getVectorId()));
            if (document == null) {
                return null;
            }
            AiKnowledgeSegmentSearchRespVO aiKnowledgeSegmentSearchRespVO = BeanUtils.toBean(segment, AiKnowledgeSegmentSearchRespVO.class).setScore(document.getScore());

            return aiKnowledgeSegmentSearchRespVO;

        });
        //根据分数排序一下
        aiKnowledgeSegmentSearchRespVOS.sort((o1,o2)->Double.compare(o2.getScore(),o1.getScore()));
        return aiKnowledgeSegmentSearchRespVOS;

    }

    private List<Document>
    seachDocument(AiKnowledge knowledge, AiKnowledgeSegmentSearchReqVO reqVO) {
        //  根据知识库对象获取对应的向量数据库存储实例
        VectorStore vectorStore = getVectorStoreById(knowledge);

        Integer topK = ObjUtil.defaultIfNull(reqVO.getTopK(),knowledge.getTopK());

        Double similarityThreshold = ObjUtil.defaultIfNull(reqVO.getSimilarityThreshold(), knowledge.getSimilarityThreshold());
        // 1. 获取重排模型 (已升级为后台动态配置装配)
        //  获取当前系统中启用的重排模型 (RerankModel) 实例
        RerankModel activeRerankModel = getActiveRerankModel();
        // 2. 高级 RAG 优化步骤一：意图重写与关键词提炼
        // 如果输入是复杂的口语化长句，通过大模型重写为核心意图词，可以极大提升向量召回精度
        //  调用 rewriteQuery 方法，将用户口语化的长查询重写为更利于向量搜索的关键词
        String optimizedQuery = rewriteQuery(reqVO.getContent());

        //判断是否启用了重排序模型，如果启用了，就吧topk乘一个系数RERANK_RETRIEVAL_FACTOR来增大检索片段的数量，方便下一次重排序
        int searchTopk = activeRerankModel!=null ? topK * RERANK_RETRIEVAL_FACTOR : topK;
        double searchSimilarityThreshold = activeRerankModel != null ? SIMILARITY_THRESHOLD_ACCEPT_ALL : similarityThreshold;

        //构造查询条件构造器
        SearchRequest.Builder searchRequestBulider = SearchRequest.builder()
                .query(optimizedQuery)
                .topK(searchTopk)
                .similarityThreshold(searchSimilarityThreshold)
                .filterExpression(new FilterExpressionBuilder()
                        .eq(VECTOR_STORE_METADATA_KNOWLEDGE_ID, reqVO.getKnowledgeId().toString()).build());
        //调用vectorStore的方法去进行检索
        List<Document> segments  = vectorStore.similaritySearch(searchRequestBulider.build());
        if(CollUtil.isEmpty(segments)){
            return segments;
        }
        //去重列表，用来判断是否有重复的片段
        Set<String> SeenSegmentIds = new HashSet<>();

        //结果列表
        List<Document> uniqueSegments = new ArrayList<>();

        //遍历初筛之后的片段列表
        for(Document seg : segments){
            //取出片段列表对应的片段id
            Object segmentId  = seg.getMetadata().get(VECTOR_STORE_METADATA_SEGMENT_ID);


            if(segmentId!=null){
                String segIdStr=segmentId.toString();

                //如果id在set里面已经出现过，就代表片段之前已经出现了一次
                if(SeenSegmentIds.contains(segIdStr)){
                    continue;
                }
                //如果是第一次出现就加入set
                SeenSegmentIds.add(segIdStr);
            }
            //然后把片段加入结构列表
            uniqueSegments.add(seg);
        }
        //最后拿结果列表覆盖
        segments = uniqueSegments;

        if(activeRerankModel!=null){
            //重排序。原片段，初筛之后的片段，以及条件
            RerankResponse response = activeRerankModel.call(new RerankRequest(reqVO.getContent(),segments, DashScopeRerankOptions.builder().withTopN(topK).build()));
            //documentWithScore就是重排序之后的结果，取分数看他是不是大于我们的要求，true输出，false至null
            segments = CollectionUtils.convertList(response.getResults(),
                    documentWithScore -> documentWithScore.getScore()
                            >=similarityThreshold?documentWithScore.getOutput():null);
        }
        // 累加返回的切片 Token 大小，超过预算上限则提前截断，保护上下文窗口并节约消耗成本
        //  创建一个新的列表用来保存满足 Token 预算限制的文档列表
        List<Document> budgetedDocument = new ArrayList<>();
        //  初始化当前已累加的 Token 总数为 0
        int currentTokenSum = 0;
        //  设定防爆舱的最大 Token 上下文预算上限值为 8000
        int maxTokenBudget = 8000;
        //  遍历重排和过滤后的文档列表
        for(Document seg : segments){
            //  估算当前文档切片的 Token 数量
            int segTokens = tokenCountEstimator.estimate(seg.getText());
            //  如果当前累计的 Token 数量加上当前文档切片 Token 超出预算，则打印警告并截断后续低得分切片
            if(currentTokenSum+segTokens>maxTokenBudget){
                log.warn("知识检索召回的 Token 总数已达预算上限 [{}], 触发动态裁剪，其余低得分切片已被截断。",maxTokenBudget);
                break;
            }
            //  将符合预算的文档切片添加到列表中
            budgetedDocument.add(seg);
            currentTokenSum+=segTokens;
        }
        //  将最终引用的 documents 指向满足 Token 预算裁剪后的列表
        segments = budgetedDocument;
        //  返回最终的文档切片列表
        return segments;

    }

    private String rewriteQuery(@NotEmpty(message = "内容不能为空") String content) {
        if(StrUtil.isEmpty(content)||content.trim().length()<=6){
            return content;
        }
        try {
            List<AiModel> chatModels = aiModelService.getModelListByStatusAndType(CommonStatusEnum.ENABLE.getStatus(), AiModelTypeEnum.CHAT.getType(), null);
            if (CollUtil.isNotEmpty(chatModels)) {
                ChatModel chatModel = aiModelService.getChatModel(chatModels.get(0).getId());
                String SystemPrompt = "你是一个资深的提示词检索改写专家，请将用户里在聊天中提到的口语化长句，重写为2~3个最核心的搜索关键词或者短句，" +
                        "去除掉没有实际意义的问候语和语气词、修饰词、主观代词。直接输出重写过的结果，" +
                        "核心词以空格分隔，并且不要带有任何的解释文字和标点符号";
                String UserPrompt = "用户输入提问" + content;
                String response = chatModel.call(SystemPrompt + "\n" + UserPrompt);
                if (StrUtils.isNotEmpty(response)) {
                    String optimized = response.trim();
                    log.info("RAG 检索提问改写成功: [{}] ➔ [{}]", content, optimized);
                    return optimized;
                }
            }
        }catch (Exception e){
            log.warn("RAG 检索提问重写失败，将回退使用用户原始提问。原因: {}", e.getMessage());
        }
           return content;


    }

    private RerankModel getActiveRerankModel() {
        try{
            //  从数据库中获取所有状态为启用、且类型为 RERANK 的重排模型列表
            List<AiModel> rerankModel = aiModelService.getModelListByStatusAndType(CommonStatusEnum.ENABLE.getStatus(), AiModelTypeEnum.RERANK.getType(), null);
            if(CollUtil.isNotEmpty(rerankModel)){
                //  根据第一个重排模型 ID 获取并返回重排模型对象
                return aiModelService.getRerankModel(rerankModel.get(0).getId());
            }

        }catch(Exception e){
            log.error("Failed to load RerankModel from database, falling back to static context bean",e);
        }
        return null;
    }

    @Override
    public List<AiKnowledgeSegment> splitContent(String url, Integer segmentMaxTokens) {
        String content = DocumentReaderUtils.readUrl(url);

        AiDocumentSplitStrategyEnum strategyEnum = detectDocumentStrategy(content,url);
        List<Document> documents = splitContentByStrategy(strategyEnum, url, segmentMaxTokens, content);

        return CollectionUtils.convertList(documents,document->{
            if(StrUtil.isEmpty(document.getText())){
                return null;
            }
            return new AiKnowledgeSegment()
                    .setContent(document.getText())
                    .setContentLength(document.getText().length())
                    .setTokens(tokenCountEstimator.estimate(document.getText()));

        });
    }

    @Override
    public List<AiKnowledgeSegmentProcessRespVO> getKnowledgeSegmentProcessList(List<Long> documentIds) {
       if(CollUtil.isEmpty(documentIds)){
           return Collections.emptyList();
       }
        return aiKnowledgeSegmentMapper.selectPossessList(documentIds);
    }
}
