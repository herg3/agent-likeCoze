package com.szb.agent.admin.service.impl;

import cn.hutool.core.codec.Base64;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.io.file.FileNameUtil;
import cn.hutool.core.util.ObjUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.http.HttpUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.Maps;
import com.szb.agent.admin.common.constants.ErrorCodeConstants;
import com.szb.agent.admin.common.enums.AiModelTypeEnum;
import com.szb.agent.admin.common.enums.AiPlatformEnum;
import com.szb.agent.admin.common.enums.CommonStatusEnum;
import com.szb.agent.admin.common.exception.ServiceException;
import com.szb.agent.admin.common.pojo.CommonResult;
import com.szb.agent.admin.common.pojo.PageResult;
import com.szb.agent.admin.common.util.ai.AiUtils;
import com.szb.agent.admin.common.util.object.BeanUtils;
import com.szb.agent.admin.common.util.object.ObjectUtils;
import com.szb.agent.admin.controller.admin.vo.*;
import com.szb.agent.admin.controller.admin.vo.graph.AiGraphExecutionTriggerReqVO;
import com.szb.agent.admin.domain.*;
import com.szb.agent.admin.mapper.AiChatConversationMapper;
import com.szb.agent.admin.mapper.AiChatMessageMapper;
import com.szb.agent.admin.mapper.AiGraphTemplateMapper;
import com.szb.agent.admin.mcp.McpClientManager;
import com.szb.agent.admin.service.plan.*;
import com.szb.agent.admin.util.FileTypeUtils;
import com.szb.agent.admin.websearch.AiWebSearchClient;
import com.szb.agent.admin.websearch.dto.AiWebSearchRequest;
import com.szb.agent.admin.websearch.dto.AiWebSearchResponse;
import io.modelcontextprotocol.client.McpSyncClient;
import jakarta.annotation.Resource;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.StreamingChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.mcp.client.common.autoconfigure.properties.McpClientCommonProperties;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.awt.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static com.szb.agent.admin.common.constants.ErrorCodeConstants.CHAT_CONVERSATION_NOT_EXISTS;
import static com.szb.agent.admin.common.constants.ErrorCodeConstants.CHAT_MESSAGE_NOT_EXIST;
import static com.szb.agent.admin.common.exception.util.ServiceExceptionUtil.exception;
import static com.szb.agent.admin.common.pojo.CommonResult.error;
import static com.szb.agent.admin.common.pojo.CommonResult.success;
import static com.szb.agent.admin.common.util.collection.CollectionUtils.convertList;
import static com.szb.agent.admin.common.util.collection.CollectionUtils.convertSet;



@Service
@Slf4j
public class AiChatMessageServiceImpl implements AiChatMessageService {
    @Resource
    private AiChatMessageMapper aiChatMessageMapper;
    @Resource
    private AiChatConversationMapper aiChatConversationMapper;
    @Resource
    private VectorMermoryService vectorMermoryService;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private ObjectMapper objectMapper;
    @Resource
    private AiModelService aiModelService;
    @Resource
    private AiKnowledgeSegmentService aiKnowledgeSegmentService;
    @Resource
    private AiChatRoleService aiChatRoleService;
    @Autowired(required = false)//不强制注入（这个还是第一次知道
    private AiWebSearchClient webSearchClient;
    @Autowired(required = false) // 由于 mcp.client.enable 配置项，可以关闭 McpSyncClient 的功能，所以这里只能不强制注入
    private List<McpSyncClient> mcpClients;

    @SuppressWarnings("SpringJavaAutowiredFieldsWarningInspection")
    @Autowired(required = false) // 由于 mcp.client.enable 配置项，可以关闭 McpSyncClient 的功能，所以这里只能不强制注入
    private McpClientCommonProperties mcpClientCommonProperties;

    @Resource
    private McpClientManager mcpClientManager;

    @Resource
    private com.szb.agent.admin.service.TraceRecorder traceRecorder;

    @Resource
    private AiMcpServerService mcpServerService;

    @Resource
    private AiSkillService skillService;

    private final Integer WEB_SEARCH_COUNT = 10;


    /**
     * 知识库转 {@link UserMessage} 的内容模版
     */
    private static final String KNOWLEDGE_USER_MESSAGE_TEMPLATE = "使用 <Reference></Reference> 标记中的内容作为本次对话的参考:\n\n" +
            "%s\n\n" + // 多个 <Reference></Reference> 的拼接
            "回答要求：\n- 避免提及你是从 <Reference></Reference> 获取的知识。";

    private static final String WEB_SEARCH_USER_MESSAGE_TEMPLATE = "使用 <WebSearch></WebSearch> 标记中的内容作为本次对话的参考:\n\n" +
            "%s\n\n" + // 多个 <WebSearch></WebSearch> 的拼接
            "回答要求：\n- 避免提及你是从 <WebSearch></WebSearch> 获取的知识。";

    /**
     * 附件转 ${@link UserMessage} 的内容模版
     */
    @SuppressWarnings("TextBlockMigration")
    private static final String Attachment_USER_MESSAGE_TEMPLATE = "使用 <Attachment></Attachment> 标记用户对话上传的附件内容:\n\n" +
            "%s\n\n" + // 多个 <Attachment></Attachment> 的拼接
            "回答要求：\n- 避免提及 <Attachment></Attachment> 附件的编码格式。";
    @Autowired
    private AiKnowledgeDocumentService aiKnowledgeDocumentService;
    @Autowired
    private AiToolService aiToolService;
    @Autowired
    private ToolCallbackResolver toolCallbackResolver;
    @Autowired
    private RedisTemplate<Object, Object> redisTemplate;
    @Resource
    private AutonomousReActExecutor autonomousReActExecutor;
    @Autowired
    private AiGraphTemplateMapper aiGraphTemplateMapper;
    @Autowired
    private AiGraphService aiGraphService;


    private <T> List<T> readListValue(String json, Class<T> tClass) {
        try {
            return objectMapper.readValue(json, objectMapper.getTypeFactory().constructCollectionType(List.class, tClass));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public Long saveChatMessage(AiChatMessageSaveReqVo saveReqVo) {

        AiChatMessage chatMessage= BeanUtils.toBean(saveReqVo, AiChatMessage.class);
        chatMessage.setCreateTime(LocalDateTime.now());
        aiChatMessageMapper.insert(chatMessage);
        return chatMessage.getId();
    }

    @Override
    public AiChatMessageSendRespVO sendMessage(AiChatMessageSendReqVO sendReqVO, Long userId) {
        //权限校验，取出对话id对应的对话
        AiChatConversation conversation = vaildChatConversationExist(sendReqVO.getConversationId());
        //从对话里取出用户id，然后对比传入的id是否一致
        if(ObjectUtils.notEqualsAny(conversation.getUserId(), userId)){
            throw exception(CHAT_CONVERSATION_NOT_EXISTS);
        }
        //取最大token数
        int maxContexts = conversation.getMaxContexts() != null ? conversation.getMaxContexts() : 10;
        //取短期记忆
        List<AiChatMessage>historyMessage = getShortTerMermory(conversation.getId(), maxContexts);
        //根据对话中取出的modelId取出可以用的模型
        AiModel aiModel = aiModelService.validateModel(conversation.getModelId());
         //然后根据模型id去构造模型的实例
        ChatModel chatModel = aiModelService.getChatModel(aiModel.getId());
        //然后拿着用户的输入内容和对话id（隔离用）去向量数据库检索切片
        List<AiKnowledgeSegmentSearchRespVO> knowledgeSegments = recallKnowledgeSegment(sendReqVO.getContent(),conversation);
        //拼出网络搜索的查询条件
        AiWebSearchRequest aiWebSearchRequest = new AiWebSearchRequest().setQuery(sendReqVO.getContent()).setSummary(true).setCount(WEB_SEARCH_COUNT);
        //判断是否开启了网络搜索，开启的话就根据条件网络搜索
        AiWebSearchResponse aiWebSearchResponse = Boolean.TRUE.equals(sendReqVO.getUseSearch()) && webSearchClient != null ?
                webSearchClient.search(aiWebSearchRequest) : null;
        //然后去拼用户的发送信息，里面有对话id，模型，用户id,角色id，消息种类，用户发送的信息，上下问，附件的url，同时入数据库
        AiChatMessage userMessage = createChatMessage(conversation.getId(), null,aiModel,
                userId, conversation.getRoleId(), MessageType.USER, sendReqVO.getContent(), sendReqVO.getUseContext(),
                null, sendReqVO.getAttachmentUrls(), null);
        //  创建并插入一条初始内容为空的表示 AI 助手回复的消息记录，关联用户的消息ID，并保存召回的知识库和搜索结果
        // 4.1 插入 assistant 接收消息
        AiChatMessage assistantMessage = createChatMessage(conversation.getId(), userMessage.getId(), aiModel,
                userId, conversation.getRoleId(), MessageType.ASSISTANT, "", sendReqVO.getUseContext(),
                knowledgeSegments, null, aiWebSearchResponse);

        //构建大模型交互的prompt
        Prompt prompt = buildPrompt(conversation,historyMessage,knowledgeSegments,aiWebSearchResponse,aiModel,sendReqVO);
        //大模型响应内容
        ChatResponse chatResponse = chatModel.call(prompt);
        String responseContent = AiUtils.getChatResponseContent(chatResponse);
        //大模型思维链
        String resoningContent = AiUtils.getChatResponseReasoningContent(chatResponse);
        assistantMessage.setContent(responseContent);
        assistantMessage.setReasoningContent(resoningContent);
        //把模型的回复跟新到刚刚入库的无模型回复的对话中
        aiChatMessageMapper.updateById(new AiChatMessage().setId(assistantMessage.getId()).setContent(responseContent).setReasoningContent(resoningContent));
        //在redis中更新短期缓存
        appendToShortHistory(conversation.getId(),userMessage,maxContexts);
        appendToShortHistory(conversation.getId(),assistantMessage,maxContexts);
        //异步落入向量库
        vectorMermoryService.asyncVectorizeChatPair(userMessage,assistantMessage);
        // 4.4 响应结果
        Map<Long, AiKnowledgeDocument> documentMap = aiKnowledgeDocumentService.getKnowledgeDocumentMap(
                convertSet(knowledgeSegments, AiKnowledgeSegmentSearchRespVO::getDocumentId));
        //  将知识库召回的分段转换为响应 VO，并为每个分段设置其所属文档的名称
        List<AiChatMessageRespVO.KnowledgeSegment> segments = BeanUtils.toBean(knowledgeSegments,
                AiChatMessageRespVO.KnowledgeSegment.class, segment -> {
                    //  根据文档ID获取对应的文档实体
                    AiKnowledgeDocument document = documentMap.get(segment.getDocumentId());
                    //  如果文档实体不为空，则设置对应的文档名称，否则设为 null
                    segment.setDocumentName(document != null ? document.getName() : null);
                });

        return new AiChatMessageSendRespVO()
                //  将用户发送的消息实体转换为消息响应格式
                .setSend(BeanUtils.toBean(userMessage, AiChatMessageSendRespVO.Message.class))
                //  将助手回复的消息实体转换为消息响应格式，并填充最终内容、引用的知识库段以及联网搜索结果列表
                .setReceive(BeanUtils.toBean(assistantMessage, AiChatMessageSendRespVO.Message.class)
                        .setContent(responseContent).setSegments(segments)
                        .setWebSearchPages(aiWebSearchResponse != null ? aiWebSearchResponse.getLists() : null));
    }

    private void appendToShortHistory(Long conversationId, AiChatMessage msg, int maxContexts) {
        String key = "chat:history" + conversationId;
        String json = stringRedisTemplate.opsForValue().get(key);
        List<AiChatMessage> historyMessage;
        if(StrUtil.isNotEmpty(json)){
        historyMessage = readListValue(json, AiChatMessage.class);
        }else{
            historyMessage = aiChatMessageMapper.selectListByConversationId(conversationId);
        }
        historyMessage.add(msg);
        int limit = maxContexts*2;
        if(historyMessage.size()>limit){
            historyMessage = historyMessage.subList(historyMessage.size()-limit,historyMessage.size());
        }
        stringRedisTemplate.opsForValue().set(key,writeValueAsSting(historyMessage),1,TimeUnit.HOURS);
    }

    private Prompt buildPrompt(AiChatConversation conversation, List<AiChatMessage> historyMessage,
                               List<AiKnowledgeSegmentSearchRespVO> knowledgeSegments,
                               AiWebSearchResponse aiWebSearchResponse, AiModel aiModel,
                               AiChatMessageSendReqVO sendReqVO) {
        //  初始化存储所有对话消息（包括系统消息、上下文历史消息、当前用户消息等）的列表容器
        List<Message> chatMessages = new ArrayList<>();
        //  判断对话是否配置了系统提示词（角色设定），如果不为空则作为 SystemMessage 添加到消息列表中
        // 1.1 System Context 角色设定
        if (StrUtil.isNotBlank(conversation.getSystemMessage())) {
            //  创建 SystemMessage 实例并加入消息列表
            chatMessages.add(new SystemMessage(conversation.getSystemMessage()));
        }

        //  过滤出符合最大上下文数量限制且关联的聊天消息作为本次请求的上下文历史消息
        // 1.2 历史 history message 历史消息h
        List<AiChatMessage> contextMessages = filterContextMessages(historyMessage, conversation, sendReqVO);
        //  遍历符合条件的上下文消息，将其封装并添加到消息列表中
        contextMessages.forEach(message -> {
            //  根据消息类型（USER/ASSISTANT）和内容构建 Spring AI Message 对象并加入消息列表
            chatMessages.add(AiUtils.buildMessage(message.getType(), message.getContent()));
            //  根据消息中的附件 URLs 构建表示附件内容的 UserMessage
            UserMessage attachmentUserMessage = buildAttachmentUserMessage(message.getAttachmentUrls());
            //  如果附件消息构建成功（不为空），则也作为上下文的一部分添加到消息列表中
            if (attachmentUserMessage != null) {
                //  将附件的 UserMessage 添加到消息列表
                chatMessages.add(attachmentUserMessage);
            }
            // TODO 历史的知识库；历史的搜索，要不要拼接？
        });
        //取出用户当前发送的最新内容作为用户消息
        chatMessages.add(new UserMessage(sendReqVO.getContent()));

        if(CollUtil.isNotEmpty(knowledgeSegments)){
            String reference = knowledgeSegments.stream()
                    .map(segment->"<Reference>"+segment.getContent()+"</Reference>")
                    .collect(Collectors.joining("\n\n"));
            chatMessages.add(new UserMessage(String.format(KNOWLEDGE_USER_MESSAGE_TEMPLATE, reference)));
        }

        //  判断联网搜索结果及网页列表是否不为空，若不为空则组装网页参考信息并添加
        // 1.5 联网搜索，通过 UserMessage 实现
        if (aiWebSearchResponse != null && CollUtil.isNotEmpty(aiWebSearchResponse.getLists())) {
            //  遍历所有搜索到的网页，并使用 <WebSearch> 标签进行包裹和属性标识，提取其摘要或片段内容并进行换行拼接
            String webSearch = aiWebSearchResponse.getLists().stream()
                    .map(page -> {
                        //  获取并格式化网页摘要，如果摘要不为空则格式化为 Summary 部分
                        String summary = StrUtil.isNotEmpty(page.getSummary()) ?
                                "\nSummary: " + page.getSummary() : "";
                        //  返回带有 title 和 url 属性的 WebSearch 标记 XML 块，内容默认为摘要，无摘要则使用 snippet
                        return "<WebSearch title=\"" + page.getTitle() + "\" url=\"" + page.getUrl() + "\">"
                                + StrUtil.blankToDefault(page.getSummary(), page.getSnippet()) + "</WebSearch>";
                    })
                    .collect(Collectors.joining("\n\n"));
            //  按照搜索模板格式化联网搜索数据，并作为 UserMessage 添加到消息列表中
            chatMessages.add(new UserMessage(String.format(WEB_SEARCH_USER_MESSAGE_TEMPLATE, webSearch)));
        }

        //  判断本次发送的消息是否附带了附件，若是则构建当前消息的附件内容并添加
        // 1.6 附件，通过 UserMessage 实现
        if (CollUtil.isNotEmpty(sendReqVO.getAttachmentUrls())) {
            //  根据当前的附件 URLs 列表构建附件形式的 UserMessage
            UserMessage attachmentUserMessage = buildAttachmentUserMessage(sendReqVO.getAttachmentUrls());
            //  如果构建的附件消息不为空，则添加到消息列表中
            if (attachmentUserMessage != null) {
                //  将附件 UserMessage 存入消息队列
                chatMessages.add(attachmentUserMessage);
            }
        }
        List<ToolCallback> toolCallbacks = getToolCallbackListByRoleId(conversation.getRoleId(),sendReqVO.getContent());
        //  如果工具回调列表不为空，则构建通用的工具上下文（如携带当前用户 ID），否则返回空 Map
        Map<String, Object> toolContext = CollUtil.isNotEmpty(toolCallbacks) ?
                AiUtils.buildCommonToolContext(conversation.getUserId(), conversation.getId())
                : Map.of();
        //  校验并获取平台枚举值，用于构建具体的 ChatOptions
        // 2.2 构建 ChatOptions 对象
        AiPlatformEnum platform = AiPlatformEnum.validatePlatform(aiModel.getPlatform());
        //  组装各配置项（平台、模型名称、温度、最大 Token 限制、工具回调列表、上下文和是否开启深度思考）构建 ChatOptions 配置对象
        ChatOptions chatOptions = AiUtils.buildChatOptions(platform, aiModel.getModel(),
                conversation.getTemperature(), conversation.getMaxTokens(),
                toolCallbacks, toolContext, sendReqVO.getUseReasoning());
        //  将整合完毕的消息列表和大模型配置参数封装进 Prompt 对象并返回
        return new Prompt(chatMessages, chatOptions);


    }

    private List<ToolCallback> getToolCallbackListByRoleId(Long roleId,  String content) {
        if(roleId==null){
            return null;
        }
        AiChatRole role = aiChatRoleService.getChatRole(roleId);
        if(role == null){
            return null;
        }
        List<ToolCallback> toolCallbacks =new ArrayList<>();
        if(CollUtil.isNotEmpty(role.getToolIds())){
            Set<String> toolNames = convertSet(aiToolService.getToolList(role.getToolIds()),AiTool::getName);
            toolNames.forEach(toolName->{
                ToolCallback toolCallback = toolCallbackResolver.resolve(toolName);
                if(toolCallback!=null){
                    toolCallbacks.add(toolCallback);
                }
            });

        }

        //  第二步：处理角色关联的 MCP (Model Context Protocol) 客户端工具
        appendMcpToolCallbacks(toolCallbacks, role);

        ToolCallback historyMemoryTool = toolCallbackResolver.resolve("query_historical_conversation");
        if (historyMemoryTool != null) {
            toolCallbacks.add(historyMemoryTool);
        }
        ToolCallback semanticMemoryTool = toolCallbackResolver.resolve("queryHistoryBySemantic");
        if (semanticMemoryTool != null) {
            toolCallbacks.add(semanticMemoryTool);
        }
        //  第四步：动态整合启用中的 AI 技能 (Skills，支持角色白名单与 Skill RAG 意图检索降噪)
        if (skillService != null) {
            List<AiSkill> activeSkills;
            if (CollUtil.isNotEmpty(role.getSkillIds())) {
                // 若当前角色显式配置了专属技能列表，则限定在该角色的技能集合内
                java.util.Set<Long> allowedSkillIds = new java.util.HashSet<>(role.getSkillIds());
                if (StrUtil.isNotBlank(content)) {
                    activeSkills = skillService.searchSkillsByRag(content, 5).stream()
                            .filter(s -> allowedSkillIds.contains(s.getId()))
                            .toList();
                    if (CollUtil.isEmpty(activeSkills)) {
                        activeSkills = skillService.getSkillListByStatus(CommonStatusEnum.ENABLE.getStatus()).stream()
                                .filter(s -> allowedSkillIds.contains(s.getId()))
                                .toList();
                    }
                } else {
                    activeSkills = skillService.getSkillListByStatus(CommonStatusEnum.ENABLE.getStatus()).stream()
                            .filter(s -> allowedSkillIds.contains(s.getId()))
                            .toList();
                }
            } else {
                // 若角色未显式限制技能，则全局按用户输入意图召回 Top 5 技能
                if (StrUtil.isNotBlank(content)) {
                    activeSkills = skillService.searchSkillsByRag(content, 5);
                } else {
                    activeSkills = skillService.getSkillListByStatus(CommonStatusEnum.ENABLE.getStatus());
                }
            }
            if (CollUtil.isNotEmpty(activeSkills)) {
                activeSkills.forEach(skill -> {
                    ToolCallback skillCallback = skillService.buildSkillToolCallback(skill);
                    if (skillCallback != null) {
                        toolCallbacks.add(skillCallback);
                    }
                });
            }
        }

        //  第五步：按工具名称进行全局去重，避免普通工具、MCP工具、系统记忆工具、Skill等因同名导致 Spring AI 抛出异常
        Map<String, ToolCallback> uniqueToolCallbackMap = new LinkedHashMap<>();
        for (ToolCallback callback : toolCallbacks) {
            if (callback != null) {
                callback.getToolDefinition();
                if (StrUtil.isNotBlank(callback.getToolDefinition().name())) {
                    uniqueToolCallbackMap.putIfAbsent(callback.getToolDefinition().name(), callback);
                }
            }
        }

        //  链路 trace：为每个工具包一层调用记录装饰器，解决"工具调用是黑盒"
        List<ToolCallback> tracedCallbacks = new ArrayList<>();
        for (ToolCallback cb : uniqueToolCallbackMap.values()) {
            tracedCallbacks.add(new com.szb.agent.admin.tool.ToolTraceWrapper(cb, traceRecorder));
        }
        return tracedCallbacks;


    }

    private List<AiChatMessage> filterContextMessages(List<AiChatMessage> historyMessage, AiChatConversation conversation, AiChatMessageSendReqVO sendReqVO) {
        //  归一化最大上下文条数：数据库为空时使用默认值 10，避免后续自动拆箱 NPE
        int maxContexts = conversation.getMaxContexts() != null ? conversation.getMaxContexts() : 10;
        if(conversation.getMaxContexts()==null&&ObjectUtils.notEqualsAny(sendReqVO.getUseContext(),Boolean.TRUE)){
            return Collections.EMPTY_LIST;
        }
        List<AiChatMessage> contextMessage = new ArrayList<>(maxContexts*2);
        for(int i = historyMessage.size()-1;i>=0;i--){
            AiChatMessage assistantMessage = CollUtil.get(historyMessage, i);
            //  校验 AI 消息是否为空，或其关联的回复消息 ID (replyId) 是否为空，若是则跳过（表示此消息无法配对）
            if (assistantMessage == null || assistantMessage.getReplyId() == null) {
                //  跳过不合格的记录
                continue;
            }
            //  获取 AI 回复消息的前一条消息，按照插入逻辑，一般即为与之配对的用户消息
            AiChatMessage userMessage = CollUtil.get(historyMessage, i - 1);
            //  校验用户消息是否存在，且其 ID 是否与 AI 消息的回复 ID 匹配，同时确保 AI 消息内容不为空，若有不匹配则跳过
            if (userMessage == null
                    || ObjUtil.notEqual(assistantMessage.getReplyId(), userMessage.getId())
                    || StrUtil.isEmpty(assistantMessage.getContent())) {
                //  跳过不匹配或者为空的上下文消息组
                continue;
            }
            contextMessage.add(assistantMessage);
            contextMessage.add(userMessage);
            if(contextMessage.size()>=maxContexts*2){
                break;
            }

        }
        Collections.reverse(contextMessage);
        return contextMessage;


    }
    private UserMessage buildAttachmentUserMessage(List<String> attachmentUrls) {
        //  判断传入的附件链接列表是否为空，若为空则直接返回 null
        if (CollUtil.isEmpty(attachmentUrls)) {
            //  返回空
            return null;
        }
        //  创建一个 LinkedHashMap 来存储附件文件名到附件解析内容的映射，并初始化其预期大小为附件列表长度
        // 读取文件内容
        Map<String, String> attachmentContents = Maps.newLinkedHashMapWithExpectedSize(attachmentUrls.size());
        //  循环遍历每一个附件 URL 地址
        for (String attachmentUrl : attachmentUrls) {
            //  使用 try-catch 块捕获处理单个文件时的异常，避免单个文件处理失败导致整个流程中断
            try {
                //  通过 Hutool 工具类提取 URL 链接中的文件名
                String name = FileNameUtil.getName(attachmentUrl);
                //  根据文件名获取文件的 MIME 类型，以此来判定文件是图片还是普通文本
                String mineType = FileTypeUtils.getMineType(name);
                //  定义存储解析后文本内容的字符串变量
                String content;
                //  判断该文件是否属于图片文件类型
                if (FileTypeUtils.isImage(mineType)) {
                    //  如果是图片，则调用 HttpUtil 下载该图片的二进制字节数组
                    // 特殊：图片则转为 Base64
                    byte[] bytes = HttpUtil.downloadBytes(attachmentUrl);
                    //  将下载的二进制字节数组进行 Base64 编码，转换为文本字符串
                    content = Base64.encode(bytes);
                } else {
                    //  如果是普通文本或文档，则调用知识库文档服务读取 URL 路径指向的文件文本内容
                    content = aiKnowledgeDocumentService.readUrl(attachmentUrl);
                }
                //  如果解析出的附件内容不为空，则将文件名和文件内容以键值对形式放入 Map 容器中
                if (StrUtil.isNotEmpty(content)) {
                    //  将文件名和内容存入 Map 中
                    attachmentContents.put(name, content);
                }
            } catch (Exception e) {
                //  打印读取附件异常的错误日志，并继续循环处理后续附件
                log.error("[buildAttachmentUserMessage][读取附件({}) 发生异常]", attachmentUrl, e);
            }
        }
        //  遍历完所有附件后，如果可识别解析的附件内容 Map 为空，则直接返回 null
        if (CollUtil.isEmpty(attachmentContents)) {
            //  返回空
            return null;
        }

        //  将解析成功的附件内容遍历，并使用 <Attachment> 标签对文件内容进行包裹，记录文件名属性，最后用双换行符拼接
        // 拼接 UserMessage 消息
        String attachment = attachmentContents.entrySet().stream()
                .map(entry -> "<Attachment name=\"" + entry.getKey() + "\">" + entry.getValue() + "</Attachment>")
                .collect(Collectors.joining("\n\n"));
        //  根据附件用户消息模版格式化拼接好的内容，组装并返回一个 UserMessage 对象
        return new UserMessage(String.format(Attachment_USER_MESSAGE_TEMPLATE, attachment));
    }

    private AiChatMessage createChatMessage(Long conversationId, Long replyId, AiModel aiModel, Long userId,
                                            Long roleId, MessageType messageType,  String content, Boolean useContext,
                                            List<AiKnowledgeSegmentSearchRespVO> knowledgeSegments,List<String> attachmentUrls,
                                            AiWebSearchResponse webSearchResponse) {
        AiChatMessage message = new AiChatMessage().setConversationId(conversationId).setReplyId(replyId)
                .setModel(aiModel.getModel()).setModelId(aiModel.getId()).setUserId(userId).setRoleId(roleId)
                .setType(messageType.getValue()).setContent(content).setUseContext(useContext)
                //  使用雪花算法生成唯一的业务消息编码
                .setCode(cn.hutool.core.util.IdUtil.getSnowflakeNextIdStr())
                //  将召回的知识库分段对象列表转换为其对应的分段ID列表，并存入消息实体中
                .setSegmentIds(convertList(knowledgeSegments, AiKnowledgeSegmentSearchRespVO::getId))
                //  设置消息附件的链接地址
                .setAttachmentUrls(attachmentUrls);
        //  判断联网搜索响应是否不为空，如果不为空，则将搜索到的网页结果列表存入消息实体中
        if (webSearchResponse != null) {
            //  设置消息实体中的网页搜索列表字段
            message.setWebSearchPages(webSearchResponse.getLists());
        }
        //  设置当前消息记录的创建时间为系统的当前本地时间
        message.setCreateTime(LocalDateTime.now());
        //  调用数据库 mapper，将新组装的消息实体记录插入到数据库中
        aiChatMessageMapper.insert(message);
        //  返回插入成功后的消息实体对象
        return message;

    }

    private List<AiKnowledgeSegmentSearchRespVO> recallKnowledgeSegment(@NotEmpty(message = "聊天内容不能为空") String content, AiChatConversation conversation) {
        Long roleId = conversation.getRoleId();
        AiChatRole chatRole = aiChatRoleService.getChatRole(roleId);
        if(chatRole==null||CollUtil.isEmpty(chatRole.getKnowledgeIds())){
            return Collections.EMPTY_LIST;
        }
        List<AiKnowledgeSegmentSearchRespVO> knowledgeSegments = new ArrayList<>();

        for (Long knowledgeId : chatRole.getKnowledgeIds()) {
            AiKnowledgeSegmentSearchReqVO aiKnowledgeSegmentSearchReqVO = new AiKnowledgeSegmentSearchReqVO().setKnowledgeId(knowledgeId).setContent(content);
            try {
                List<AiKnowledgeSegmentSearchRespVO> knowledgeSegmentSearchRespVOS = aiKnowledgeSegmentService.searchKnowledgeSegment(aiKnowledgeSegmentSearchReqVO);
                knowledgeSegments.addAll(knowledgeSegmentSearchRespVOS);
            } catch (ServiceException e) {
                //  知识库已删除或不存在时跳过该知识库，避免整个聊天请求失败，仅记录警告日志
                log.warn("[recallKnowledgeSegment][知识库(ID:{})不可用，已跳过检索: {}]", knowledgeId, e.getMessage());
            }
        }
        return knowledgeSegments;

    }

    private List<AiChatMessage> getShortTerMermory(Long conversationId, int maxContexts) {
        //短期记忆是基于redis，先看redis，没有再查库并更新缓存
        //拼key
        String key = "chat:history"+conversationId;
        //查josn
        String json = stringRedisTemplate.opsForValue().get(key);
        List<AiChatMessage> historyMessages;
        if(StrUtil.isNotEmpty(json)){
            //把josn转换为对象
             historyMessages = readListValue(json, AiChatMessage.class);
            log.info("短期记忆命中成功，key{}，消息数量{}",key,historyMessages.size());
        }else{
            log.info("短期记忆命中失败，key{}",key);
            //通过对话id从数据库取出该对话
            historyMessages = aiChatMessageMapper.selectListByConversationId(conversationId);
            int limit = maxContexts * 2;
            if(historyMessages.size()>limit){
                //截取对话
                historyMessages = historyMessages.subList(historyMessages.size()-limit,historyMessages.size());
            }
            //重建缓存
            stringRedisTemplate.opsForValue().set(key,writeValueAsSting(historyMessages),1, TimeUnit.HOURS);
        }
        return historyMessages;

    }

    private String writeValueAsSting(Object obj) {
        try {
           return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    private AiChatConversation vaildChatConversationExist(@NotNull(message = "聊天对话编号不能为空") Long conversationId) {
        if(conversationId==null){
            return null;
        }
        AiChatConversation conversation = aiChatConversationMapper.selectById(conversationId);
        return conversation;
    }

    @Override
    public Flux<CommonResult<AiChatMessageSendRespVO>> sendChatMessageStream(AiChatMessageSendReqVO sendReqVO, Long userId) {
        //权限校验，取出对话id对应的对话
        AiChatConversation conversation = vaildChatConversationExist(sendReqVO.getConversationId());
        //从对话里取出用户id，然后对比传入的id是否一致
        if(ObjectUtils.notEqualsAny(conversation.getUserId(), userId)){
            throw exception(CHAT_CONVERSATION_NOT_EXISTS);
        }
        long traceStartTime = System.currentTimeMillis();
        //取最大token数
        int maxContexts = conversation.getMaxContexts() != null ? conversation.getMaxContexts() : 10;
        //取短期记忆
        List<AiChatMessage>historyMessage = getShortTerMermory(conversation.getId(), maxContexts);
        //根据对话中取出的modelId取出可以用的模型
        AiModel aiModel = aiModelService.validateModel(conversation.getModelId());
        //
        ChatModel chatModel = aiModelService.getChatModel(aiModel.getId());
        //然后根据模型id去构造模型的实例
        StreamingChatModel streamingChatModel = aiModelService.getChatModel(aiModel.getId());
        //然后拿着用户的输入内容和对话id（隔离用）去向量数据库检索切片
        List<AiKnowledgeSegmentSearchRespVO> knowledgeSegments = recallKnowledgeSegment(sendReqVO.getContent(),conversation);
        //拼出网络搜索的查询条件
        AiWebSearchRequest aiWebSearchRequest = new AiWebSearchRequest().setQuery(sendReqVO.getContent()).setSummary(true).setCount(WEB_SEARCH_COUNT);
        //判断是否开启了网络搜索，开启的话就根据条件网络搜索
        AiWebSearchResponse aiWebSearchResponse = Boolean.TRUE.equals(sendReqVO.getUseSearch()) && webSearchClient != null ?
                webSearchClient.search(aiWebSearchRequest) : null;
        //然后去拼用户的发送信息，里面有对话id，模型，用户id,角色id，消息种类，用户发送的信息，上下问，附件的url，同时入数据库
        AiChatMessage userMessage = createChatMessage(conversation.getId(), null,aiModel,
                userId, conversation.getRoleId(), MessageType.USER, sendReqVO.getContent(), sendReqVO.getUseContext(),
                null, sendReqVO.getAttachmentUrls(), null);
        //  创建并插入一条初始内容为空的表示 AI 助手回复的消息记录，关联用户的消息ID，并保存召回的知识库和搜索结果
        // 4.1 插入 assistant 接收消息
        AiChatMessage assistantMessage = createChatMessage(conversation.getId(), userMessage.getId(), aiModel,
                userId, conversation.getRoleId(), MessageType.ASSISTANT, "", sendReqVO.getUseContext(),
                knowledgeSegments, null, aiWebSearchResponse);
        //开启planning模式
        if(sendReqVO.getUsePlan()&&autonomousReActExecutor !=null) {
            return sendAutonomousReActExecutor(conversation,historyMessage,knowledgeSegments,aiWebSearchResponse,aiModel,chatModel,streamingChatModel,userMessage,assistantMessage,maxContexts,sendReqVO,userId,sendReqVO.getGraphId());
        }
        if (sendReqVO.getGraphId() != null) {
            return sendWorkflowMessageStream(conversation, userMessage, assistantMessage, maxContexts, sendReqVO, userId);
        }


        //构建大模型交互的prompt
        Prompt prompt = buildPrompt(conversation,historyMessage,knowledgeSegments,aiWebSearchResponse,aiModel,sendReqVO);
        Flux<ChatResponse> streamResponse = com.szb.agent.admin.util.ReactiveStreamUtils.executeWithRetryFlux(chatModel.stream(prompt));


       //用于存储最后的输出结果
        StringBuffer contentBuffer = new StringBuffer();
        //用于存储最后的思维链结果
        StringBuffer reasoningContentBuffer = new StringBuffer();

        //用于判断是否是第一个chunk
        AtomicBoolean firstExecuteFlag = new AtomicBoolean(true);
        AtomicReference<List<AiChatMessageRespVO.KnowledgeSegment>> cacheSegment = new AtomicReference<>();
        AtomicReference<List<AiWebSearchResponse.WebPage>> cacheWebSearchPages = new AtomicReference<>();

        Flux<CommonResult<AiChatMessageSendRespVO>> responseStream = streamResponse.map(chunk->{
            if(StrUtil.isEmpty(contentBuffer)){
                if(firstExecuteFlag.compareAndExchange(true,false)){

                    Map<Long,AiKnowledgeDocument> documentMap =  aiKnowledgeDocumentService.getKnowledgeDocumentMap(
                            convertSet( knowledgeSegments,AiKnowledgeSegmentSearchRespVO::getDocumentId));

                    cacheSegment.set(BeanUtils.toBean(knowledgeSegments,AiChatMessageRespVO.KnowledgeSegment.class,segment->{

                        AiKnowledgeDocument document = documentMap.get(segment.getDocumentId());

                        segment.setDocumentName(document!=null?document.getName():null);
                    }));
                    //  如果联网搜索结果不为空，则将其网页列表存入 cacheWebSearchPages 中缓存
                    if (aiWebSearchResponse != null) {
                        //  缓存联网搜索出来的网页列表
                        cacheWebSearchPages.set(aiWebSearchResponse.getLists());
                    }
                }
            }
            String newContent = AiUtils.getChatResponseContent(chunk);
            String newReasoningContent = AiUtils.getChatResponseReasoningContent(chunk);
            //  如果新内容不为空，则追加到完整内容 StringBuffer 容器中
            if (StrUtil.isNotEmpty(newContent)) {
                //  追加生成的响应文本
                contentBuffer.append(newContent);
            }
            //  如果新生成的推理内容不为空，则追加到完整推理 StringBuffer 容器中
            if (StrUtil.isNotEmpty(newReasoningContent)) {
                //  追加生成的推理过程内容
                reasoningContentBuffer.append(newReasoningContent);
            }
            return success(new AiChatMessageSendRespVO()
                    //  将用户发送的消息实体转换为消息响应格式
                    .setSend(BeanUtils.toBean(userMessage, AiChatMessageSendRespVO.Message.class))
                    //  将助手回复的消息实体转换为消息响应格式，并填充当前分片文本内容、推理过程内容、知识分段 and 搜索网页结果
                    .setReceive(BeanUtils.toBean(assistantMessage, AiChatMessageSendRespVO.Message.class)
                            //  避免 newContent 为 null，确保为字符串
                            .setContent(StrUtil.nullToDefault(newContent, "")) // 避免 null 的 情况
                            //  避免 newReasoningContent 为 null，确保为字符串
                            .setReasoningContent(StrUtil.nullToDefault(newReasoningContent, "")) // 避免 null 的 情况
                            //  设置缓存好的知识库关联分段列表
                            .setSegments(cacheSegment.get()).setWebSearchPages(cacheWebSearchPages.get()))); // 知识库 + 联网搜索
        }).doOnComplete(()->{
            aiChatMessageMapper.updateById(
                    new AiChatMessage().setId(assistantMessage.getId()).setContent(contentBuffer.toString())
                            .setReasoningContent(reasoningContentBuffer.toString()));
            // 更新内存中 assistantMessage 消息对象的实际生成内容
            assistantMessage.setContent(contentBuffer.toString()).setReasoningContent(reasoningContentBuffer.toString());
            // 将当前的用户请求消息和助手的回复消息同步追加至 Redis 短期记忆缓存中
            appendToShortHistory(conversation.getId(), userMessage, maxContexts);
            appendToShortHistory(conversation.getId(), assistantMessage, maxContexts);

            // 异步将问答对提取并向量化写入 Qdrant 长期记忆向量库中
            vectorMermoryService.asyncVectorizeChatPair(userMessage, assistantMessage);

            // 链路 trace：成功
            traceRecorder.record(AiTrace.builder()
                    .traceId(userMessage.getCode())
                    .conversationId(conversation.getId())
                    .userId(userId)
                    .type("chat")
                    .model(aiModel.getModel())
                    .status(1)
                    .costMs(System.currentTimeMillis() - traceStartTime)
                    .build());
        }).doOnError(throwable -> {
            //  流式传输发生异常时，记录错误日志，包含用户ID、请求参数以及异常堆栈
            log.error("[sendChatMessageStream][userId({}) sendReqVO({}) 发生异常]", userId, sendReqVO, throwable);
            //  如果当前 contentBuffer 中已经有拼接的内容，则将其作为未完结的响应更新至数据库中
            // 如果有内容，则更新内容
            if (StrUtil.isNotEmpty(contentBuffer)) {
                //  将异常中断前已生成的内容更新保存到数据库中
               aiChatMessageMapper.updateById(new AiChatMessage().setId(assistantMessage.getId())
                        .setContent(contentBuffer.toString()).setReasoningContent(reasoningContentBuffer.toString()));
            } else {
                //  如果流式响应刚开始就抛出异常且没有生成任何内容，则将之前创建的空回复消息记录从数据库中物理删除
                // 否则，则进行删除
                aiChatMessageMapper.deleteById(assistantMessage.getId());
            }

            // 链路 trace：失败
            traceRecorder.record(AiTrace.builder()
                    .traceId(userMessage.getCode())
                    .conversationId(conversation.getId())
                    .userId(userId)
                    .type("chat")
                    .model(aiModel.getModel())
                    .status(2)
                    .costMs(System.currentTimeMillis() - traceStartTime)
                    .errorMsg(throwable.getMessage())
                    .build());
        }).doOnCancel(() -> {
            //  当用户主动取消/中断流式请求时，记录提示日志
            log.info("[sendChatMessageStream][userId({}) sendReqVO({}) 取消请求]", userId, sendReqVO);
            //  如果当前 contentBuffer 中已经有拼接的内容，则将已生成的内容保存到数据库中
            // 如果有内容，则更新内容
            if (StrUtil.isNotEmpty(contentBuffer)) {
                //  将用户取消前已生成的内容更新保存到数据库中
                aiChatMessageMapper.updateById(new AiChatMessage().setId(assistantMessage.getId())
                        .setContent(contentBuffer.toString()).setReasoningContent(reasoningContentBuffer.toString()));
            } else {
                //  如果用户在生成任何内容前取消，则将这条助手的消息记录从数据库中删除
                // 否则，则进行删除
                aiChatMessageMapper.deleteById(assistantMessage.getId());
            }
        }).onErrorResume(error -> Flux.just(error(ErrorCodeConstants.CHAT_STREAM_ERROR)));

     return responseStream;

    }

    private Flux<CommonResult<AiChatMessageSendRespVO>> sendWorkflowMessageStream(AiChatConversation conversation, AiChatMessage userMessage, AiChatMessage assistantMessage, int maxContexts, AiChatMessageSendReqVO sendReqVO, Long userId) {
        AiGraphTemplate template = aiGraphTemplateMapper.selectById(sendReqVO.getGraphId());
        String templateName = template != null ? template.getName() : "工作流 #" + sendReqVO.getGraphId();

        StringBuffer contentBuffer = new StringBuffer();

        return Flux.<String>create(sink->{
            try{
                sink.next("🚀 **已启动工作流执行**：【" + templateName + "】\n\n");
                sink.next("⚙️ 正在驱动有向图节点状态机调度...\n\n");
                //构造输入
                Map<String,Object> inputs = new HashMap<>();
                inputs.put("query",sendReqVO.getContent());
                inputs.put("conversationId", conversation.getId());
                inputs.put("userId", userId);
               //构造实例入参
                AiGraphExecutionTriggerReqVO triggerReqVO = AiGraphExecutionTriggerReqVO.builder()
                        .graphId(sendReqVO.getGraphId())
                        .inputs(inputs)
                        .autoRun(true)
                        .build();
                //触发启动工作流
                Long executeId = aiGraphService.triggerExecution(triggerReqVO,userId);
                //拿到实例
                AiGraphExecution execution = aiGraphService.getExecution(executeId);
                //拿到缓存点
                List<AiGraphCheckpoint> checkpoints = aiGraphService.getCheckpointList(executeId);

                if (CollUtil.isNotEmpty(checkpoints)) {
                    sink.next("📍 **流程流转轨迹**：\n");
                    for (AiGraphCheckpoint cp : checkpoints) {
                        sink.next(String.format("- 节点 `[%s]` 执行完成（检查点 #%d）\n", cp.getNodeCode(), cp.getId()));
                    }
                    sink.next("\n---\n\n");
                }
                if (execution != null && execution.getStatus() == 2) {
                    sink.next("🎯 **执行结果输出**：\n\n");
                    sink.next(extractOutputFromStateData(execution.getStateData()));
                } else if (execution != null && execution.getStatus() == 1) {
                    sink.next(String.format("⏸️ **流程已挂起等待**：当前已推进至人工审批节点 `[%s]`，等待管理员或审批人核准后恢复执行（执行编码: `%s`）。\n",
                            execution.getCurrentNodeCode(), execution.getCode()));
                } else {
                    sink.next("⚠️ **工作流执行异常中断**，请前往工作流监控中心排查详情。\n");
                }
                sink.complete();
            }catch(Exception e){
                log.error("[sendWorkflowMessageStream] 执行工作流异常", e);
                sink.next("\n\n❌ 执行工作流异常：" + e.getMessage());
                sink.complete();
            }
        }).map(chunk -> {
            if (StrUtil.isNotEmpty(chunk)) {
                contentBuffer.append(chunk);
            }
            return success(new AiChatMessageSendRespVO()
                    .setSend(BeanUtils.toBean(userMessage, AiChatMessageSendRespVO.Message.class))
                    .setReceive(BeanUtils.toBean(assistantMessage, AiChatMessageSendRespVO.Message.class)
                            .setContent(chunk)
                            .setReasoningContent("")));
        }).doOnComplete(() -> {
            String fullContent = contentBuffer.toString();
            aiChatMessageMapper.updateById(new AiChatMessage().setId(assistantMessage.getId()).setContent(fullContent));
            assistantMessage.setContent(fullContent);
            appendToShortHistory(conversation.getId(), userMessage, maxContexts);
            appendToShortHistory(conversation.getId(), assistantMessage, maxContexts);
            vectorMermoryService.asyncVectorizeChatPair(userMessage, assistantMessage);
        }).doOnError(throwable -> {
            log.error("[sendWorkflowMessageStream] 发生错误", throwable);
            if (StrUtil.isNotEmpty(contentBuffer)) {
                aiChatMessageMapper.updateById(new AiChatMessage().setId(assistantMessage.getId()).setContent(contentBuffer.toString()));
            }
        });


    }


        /**
         * 从工作区 stateData JSON 中解析出最终展示内容
         */
        private String extractOutputFromStateData(String stateDataJson) {
            if (StrUtil.isBlank(stateDataJson)) {
                return "工作流已执行完毕（无数据输出）。";
            }
            try {
                Map<String, Object> stateMap = objectMapper.readValue(stateDataJson, new TypeReference<>() {
                });
                if (stateMap.containsKey("output")) {
                    return String.valueOf(stateMap.get("output"));
                } else if (stateMap.containsKey("result")) {
                    return String.valueOf(stateMap.get("result"));
                } else if (stateMap.containsKey("finalAnswer")) {
                    return String.valueOf(stateMap.get("finalAnswer"));
                } else {
                    return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(stateMap);
                }
            } catch (Exception e) {
                return stateDataJson;
            }
        }





    private Flux<CommonResult<AiChatMessageSendRespVO>> sendAutonomousReActExecutor(AiChatConversation conversation, List<AiChatMessage> historyMessage,
                                                                                    List<AiKnowledgeSegmentSearchRespVO> knowledgeSegments,
                                                                                    AiWebSearchResponse aiWebSearchResponse,AiModel model,
                                                                                    ChatModel chatModel, StreamingChatModel streamingChatModel,
                                                                                    AiChatMessage userMessage, AiChatMessage assistantMessage,
                                                                                    int maxContexts, AiChatMessageSendReqVO sendReqVO, Long userId,
                                                                                    Long graphId) {
        StringBuilder stringBuilder = new StringBuilder();
        List<AiChatMessage> contextMessage = filterContextMessages(historyMessage,conversation,sendReqVO);
        if(CollUtil.isNotEmpty(contextMessage)){
            stringBuilder.append("[最近对话的上下问]:\n");
            for(AiChatMessage msg : contextMessage){
                stringBuilder.append(msg.getType()).append(":").append(msg.getContent()).append("\n");
            }
            stringBuilder.append("\n");
        }
        if (CollUtil.isNotEmpty(knowledgeSegments)) {
            stringBuilder.append("【RAG 知识库参考片段】：\n");
            for (AiKnowledgeSegmentSearchRespVO seg : knowledgeSegments) {
                stringBuilder.append("- ").append(seg.getContent()).append("\n");
            }
            stringBuilder.append("\n");
        }
        if (aiWebSearchResponse != null && CollUtil.isNotEmpty(aiWebSearchResponse.getLists())) {
            stringBuilder.append("【联网搜索参考】：\n");
            for (AiWebSearchResponse.WebPage page : aiWebSearchResponse.getLists()) {
                stringBuilder.append("- ").append(page.getTitle()).append(": ")
                        .append(StrUtil.blankToDefault(page.getSummary(), page.getSnippet())).append("\n");
            }
        }
        List<ToolCallback> toolCallbacks = getToolCallbackListByRoleId(conversation.getRoleId(),sendReqVO.getContent());
        if(sendReqVO.getGraphId()!=null){
            //把工作流封装成工具
            ToolCallback workFlowTool = buildWorkFlowToolCallBack( graphId,userId);
            if(workFlowTool!=null){
                toolCallbacks.add(workFlowTool);
            }

        }
        Map<String,Object> toolcontext = CollUtil.isNotEmpty(toolCallbacks) ? AiUtils.buildCommonToolContext(conversation.getUserId(),conversation.getId()):
                Map.of();
        AiPlatformEnum platform = AiPlatformEnum.validatePlatform(model.getPlatform());
        ChatOptions toolChatOptions = AiUtils.buildChatOptions(platform, model.getModel(),
                conversation.getTemperature(), conversation.getMaxTokens(),
                toolCallbacks, toolcontext, sendReqVO.getUseReasoning());

        // 3. 启动 AutonomousReActExecutor 流
        Flux<String> planTextStream = autonomousReActExecutor.excuteAutomousStreamWithCallbacks(
                sendReqVO.getContent(),
                conversation.getSystemMessage(),
                stringBuilder.toString(),
                toolCallbacks,
                toolChatOptions,
                chatModel,
                streamingChatModel
        );
        StringBuffer contentBuffer = new StringBuffer();
        AtomicBoolean firstExecuteFlag = new AtomicBoolean(true);
        AtomicReference<List<AiChatMessageRespVO.KnowledgeSegment>> cacheSegments = new AtomicReference<>();
        AtomicReference<List<AiWebSearchResponse.WebPage>> cacheWebSearchPages = new AtomicReference<>();

        Flux<CommonResult<AiChatMessageSendRespVO>> commonResultFlux = planTextStream.map(chunk -> {
            if (firstExecuteFlag.compareAndSet(true, false)) {
                Map<Long, AiKnowledgeDocument> documentMap = aiKnowledgeDocumentService.getKnowledgeDocumentMap(
                        convertSet(knowledgeSegments, AiKnowledgeSegmentSearchRespVO::getDocumentId));
                cacheSegments.set(BeanUtils.toBean(knowledgeSegments, AiChatMessageRespVO.KnowledgeSegment.class,
                        segment -> {
                            AiKnowledgeDocument document = documentMap.get(segment.getDocumentId());
                            segment.setDocumentName(document != null ? document.getName() : null);
                        }));
                if (aiWebSearchResponse != null) {
                    cacheWebSearchPages.set(aiWebSearchResponse.getLists());
                }
            }
            if (StrUtil.isNotEmpty(chunk)) {
                contentBuffer.append(chunk);
            }
            return success(new AiChatMessageSendRespVO()
                    .setSend(BeanUtils.toBean(userMessage, AiChatMessageSendRespVO.Message.class))
                    .setReceive(BeanUtils.toBean(assistantMessage, AiChatMessageSendRespVO.Message.class)
                            .setContent(StrUtil.nullToDefault(chunk, ""))
                            .setReasoningContent("")
                            .setSegments(cacheSegments.get())
                            .setWebSearchPages(cacheWebSearchPages.get())));
        }).doOnComplete(() -> {
            aiChatMessageMapper.updateById(
                    new AiChatMessage().setId(assistantMessage.getId()).setContent(contentBuffer.toString()));
            assistantMessage.setContent(contentBuffer.toString());
            appendToShortHistory(conversation.getId(), userMessage, maxContexts);
            appendToShortHistory(conversation.getId(), assistantMessage, maxContexts);
            vectorMermoryService.asyncVectorizeChatPair(userMessage, assistantMessage);
        }).doOnError(throwable -> {
            log.error("[sendAutonomousPlanMessageStream][userId({}) sendReqVO({}) 发生异常]", userId, sendReqVO, throwable);
            if (StrUtil.isNotEmpty(contentBuffer)) {
                aiChatMessageMapper.updateById(
                        new AiChatMessage().setId(assistantMessage.getId()).setContent(contentBuffer.toString()));
            } else {
                aiChatMessageMapper.deleteById(assistantMessage.getId());
            }
        }).onErrorResume(error -> Flux.just(error(ErrorCodeConstants.CHAT_STREAM_ERROR)));


        return com.szb.agent.admin.util.ReactiveStreamUtils.attachKeepAlivePing(
                commonResultFlux,
                java.time.Duration.ofSeconds(15),
                () -> success(new AiChatMessageSendRespVO()
                        .setSend(BeanUtils.toBean(userMessage, AiChatMessageSendRespVO.Message.class))
                        .setReceive(BeanUtils.toBean(assistantMessage, AiChatMessageSendRespVO.Message.class)
                                .setContent("")
                                .setReasoningContent("")))
        );

    }

    //将工作流封装成大模型tool
    private ToolCallback buildWorkFlowToolCallBack(Long graphId, Long userId) {
            AiGraphTemplate aiGraphTemplate = aiGraphTemplateMapper.selectById(graphId);
            if(aiGraphTemplate==null){
                return null;
            }
            //构造工具名将不合法的字符压成下划线
        String cleanCode = StrUtil.isNotEmpty(aiGraphTemplate.getCode()) ? aiGraphTemplate.getCode().toLowerCase() : ("workflow_" + graphId);
        cleanCode = cleanCode.replaceAll("[^a-zA-Z0-9_]", "_");

        String ToolName = "call"+cleanCode;
        String toolDesc = String.format("[特定工作流工具%s]描述:%s,当前任务需要经过多个图流程或者复杂审批任务调用此工具",
        aiGraphTemplate.getName(),StrUtil.blankToDefault(aiGraphTemplate.getDescription(),"特定业务工作流"));
         //JSON格式的说明书
        String schema = """
                {
                  "type": "object",
                  "properties": {
                    "query": { "type": "string", "description": "传递给该工作流初始节点的任务目标或参数描述" }
                  },
                  "required": ["query"]
                }
                """;
        return new ToolCallback() {
            @org.jetbrains.annotations.NotNull
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder()
                        .name(ToolName)
                        .description(toolDesc)
                        .inputSchema(schema)
                        .build();
            }
            @org.jetbrains.annotations.NotNull
            @Override
            public String call(@NotNull String toolInput) {
                log.info("[buildWorkflowToolCallback] Planning 模式调用工作流: graphId={}, input={}", graphId, toolInput);
                try{
                    Map<String, Object> inputs = new HashMap<>();
                    if (StrUtil.isNotBlank(toolInput)) {
                        inputs = objectMapper.readValue(toolInput, new TypeReference<>() {});
                    }
                    AiGraphExecutionTriggerReqVO build = AiGraphExecutionTriggerReqVO.builder()
                            .inputs(inputs)
                            .graphId(graphId)
                            .autoRun(true)
                            .build();
                    Long executionId = aiGraphService.triggerExecution(build, userId);
                    AiGraphExecution execution = aiGraphService.getExecution(executionId);
                    if (execution != null && execution.getStatus() == 1) {
                        return String.format("工作流【%s】已启动并执行至人工审批节点[%s]，当前挂起等待审批 (实例ID: %d)。",
                                aiGraphTemplate.getName(), execution.getCurrentNodeCode(), executionId);
                    } else if (execution != null && execution.getStatus() == 2) {
                        return String.format("工作流【%s】执行成功！输出数据为: %s",
                                aiGraphTemplate.getName(), extractOutputFromStateData(execution.getStateData()));
                    } else {
                        return String.format("工作流【%s】执行异常中断 (实例ID: %d)。", aiGraphTemplate.getName(), executionId);
                    }

                }catch(Exception e){
                    return "执行工作流失败" + e.getMessage();

                }
            }
        };
    }


    @Override
    public List<AiChatMessage> getChatMessageListByConversationId(Long conversationId) {
        //  调用数据库 mapper 的接口，根据对话ID查询该对话下所有的聊天消息列表并返回
        return aiChatMessageMapper.selectListByConversationId(conversationId);
    }

    @Override
    public void deleteChatMessage(Long id, Long userId) {
        //  根据消息ID查询数据库中对应的消息记录
        // 1. 校验消息存在
        AiChatMessage message = aiChatMessageMapper.selectById(id);
        //  校验消息是否存在，以及消息的所属用户ID是否等于当前操作的用户ID，若不匹配则抛出异常
        if (message == null || ObjUtil.notEqual(message.getUserId(), userId)) {
            //  抛出消息不存在的业务异常
            throw exception(CHAT_MESSAGE_NOT_EXIST);
        }
        //  执行删除操作，在数据库中根据消息ID删除该条聊天消息记录
        // 2. 执行删除
        aiChatMessageMapper.deleteById(id);
        vectorMermoryService.deleteByConversationId(message.getId());

    }

    @Override
    public void deleteChatMessageByConversationId(Long conversationId, Long userId) {
        //  根据对话ID查询该对话下的所有聊天消息记录
        // 1. 校验消息存在
        List<AiChatMessage> messages = aiChatMessageMapper.selectListByConversationId(conversationId);
        //  校验消息列表是否为空，或者列表中第一条消息的用户ID是否与当前操作的用户ID不一致，若满足则抛出异常
        if (CollUtil.isEmpty(messages) || ObjUtil.notEqual(messages.get(0).getUserId(), userId)) {
            //  抛出消息不存在的业务异常
            throw exception(CHAT_MESSAGE_NOT_EXIST);
        }
        //  执行批量删除，根据消息列表中所有消息的 ID 集合从数据库中物理删除这些消息记录
        // 2. 执行删除
        aiChatMessageMapper.deleteByIds(convertList(messages, AiChatMessage::getId));
    }

    @Override
    public void deleteChatMessageByAdmin(Long id) {
        //  根据消息ID在数据库中查询对应的消息记录
        // 1. 校验消息存在
        AiChatMessage message = aiChatMessageMapper.selectById(id);
        //  校验消息是否存在，若为空则直接抛出消息不存在的业务异常
        if (message == null) {
            //  抛出消息不存在的业务异常
            throw exception(CHAT_MESSAGE_NOT_EXIST);
        }
        //  管理员直接执行物理删除，根据消息ID在数据库中删除该消息
        // 2. 执行删除
        aiChatMessageMapper.deleteById(id);
        vectorMermoryService.deleteByConversationId(message.getId());
    }

    @Override
    public Map<Long, Integer> getChatMessageCountMap(Collection<Long> conversationIds) {
        return aiChatMessageMapper.selectCountMapByConversationId(conversationIds);
    }

    @Override
    public PageResult<AiChatMessage> getChatMessagePage(AiChatMessagePageReqVO pageReqVO) {
        return aiChatMessageMapper.selectPage(pageReqVO);
    }

    @Override
    public void completeChatMessage(Long messageId, String content, String reasoningContent) {
        //  调用数据库 mapper 接口，根据消息 ID 更新该消息的最终回答文本内容和推理过程内容
        aiChatMessageMapper.updateById(
                new AiChatMessage().setId(messageId).setContent(content).setReasoningContent(reasoningContent)
        );
    }

    @Override
    public void failChatMessage(Long messageId, String content, String reasoningContent) {
        //  如果传入的失败回复文本内容不为空（说明已经生成了一部分内容，需要保存这部分半成品）
        if (StrUtil.isNotEmpty(content)) {
            //  更新数据库中该消息记录的内容和推理过程内容为当前已经生成的内容
            aiChatMessageMapper.updateById(
                    new AiChatMessage().setId(messageId).setContent(content).setReasoningContent(reasoningContent)
            );
        } else {
            //  如果没有生成任何内容（例如刚开始呼叫大模型就遭遇网络超时），则直接从数据库中物理删除该条空的消息记录
            aiChatMessageMapper.deleteById(messageId);
        }
    }
    private void appendMcpToolCallbacks(List<ToolCallback> toolCallbacks, AiChatRole chatRole) {
        if (chatRole == null) {
            return;
        }

        // 1. 兼容模式：加载静态 YAML 配置声明的 MCP Client (mcpClientNames)
        if (CollUtil.isNotEmpty(mcpClients) && CollUtil.isNotEmpty(chatRole.getMcpClientNames())) {
            String clientPrefix = (mcpClientCommonProperties != null && StrUtil.isNotBlank(mcpClientCommonProperties.getName()))
                    ? mcpClientCommonProperties.getName() : "agent-admin";

            chatRole.getMcpClientNames().forEach(mcpClientName -> {
                String finalMcpClientName = clientPrefix + " - " + mcpClientName;

                mcpClients.forEach(mcpClient -> {
                    if (mcpClient == null || mcpClient.getClientInfo() == null) {
                        return;
                    }
                    String currentClientName = mcpClient.getClientInfo().name();
                    boolean matched = ObjUtil.equal(currentClientName, finalMcpClientName)
                            || ObjUtil.equal(currentClientName, mcpClientName)
                            || (currentClientName != null && currentClientName.endsWith(mcpClientName));
                    if (!matched) {
                        return;
                    }

                    try {
                        SyncMcpToolCallbackProvider toolCallbackProvider = SyncMcpToolCallbackProvider.builder()
                                .mcpClients(mcpClient)
                                .build();

                        ToolCallback[] mcpToolCallbacks = toolCallbackProvider.getToolCallbacks();
                        CollUtil.addAll(toolCallbacks, mcpToolCallbacks);
                        log.info("角色 [id={}] 成功装配静态 MCP 客户端 [{}], 注入工具数: {}",
                                chatRole.getId(), currentClientName, mcpToolCallbacks.length);
                    } catch (Exception e) {
                        log.error("[appendMcpToolCallbacks] 加载静态 MCP 客户端 [{}] 工具失败: {}", currentClientName, e.getMessage());
                    }
                });
            });
        }

        // 2. 现代模式：动态加载通过后台配置的 MCP Server (mcpServerIds)
        if (CollUtil.isNotEmpty(chatRole.getMcpServerIds()) && mcpServerService != null && mcpClientManager != null) {
            try {
                List<AiMcpServer> dynamicServers = mcpServerService.getMcpServerListByIds(chatRole.getMcpServerIds());
                if (CollUtil.isNotEmpty(dynamicServers)) {
                    List<ToolCallback> dynamicCallbacks = mcpClientManager.getToolCallbacks(dynamicServers);
                    if (CollUtil.isNotEmpty(dynamicCallbacks)) {
                        CollUtil.addAll(toolCallbacks, dynamicCallbacks);
                        log.info("角色 [id={}] 成功装配动态 MCP 服务, 数量: {}, 注入工具数: {}",
                                chatRole.getId(), dynamicServers.size(), dynamicCallbacks.size());
                    }
                }
            } catch (Exception e) {
                log.error("[appendMcpToolCallbacks] 动态装配 MCP 服务工具失败，执行安全降级: {}", e.getMessage(), e);
            }
        }
    }

}
