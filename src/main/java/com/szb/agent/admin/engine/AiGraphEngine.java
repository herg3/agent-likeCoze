package com.szb.agent.admin.engine;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.szb.agent.admin.domain.*;
import com.szb.agent.admin.mapper.*;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
@Slf4j
public class AiGraphEngine {
    @Resource
    private AiGraphExecutionMapper executionMapper;

    @Resource
    private AiGraphCheckpointMapper checkpointMapper;

    @Resource
    private AiGraphNodeMapper nodeMapper;

    @Resource
    private AiGraphEdgeMapper edgeMapper;

    @Resource
    private AiChatRoleMapper chatRoleMapper;

    @Resource(name = "dashScopeChatModel")
    private Optional<ChatModel> chatModel;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.ai.tool.resolution.ToolCallbackResolver toolCallbackResolver;

    @Resource
    private ObjectMapper objectMapper;

    private final ExpressionParser spelParser = new SpelExpressionParser();

    @Transactional(rollbackFor = Exception.class)
    public AiGraphExecution excute(Long executionId) {
        AiGraphExecution execution = executionMapper.selectById(executionId);
        if (execution == null) {
            throw new IllegalArgumentException("工作流实例不存在 " + executionId);
        }
        if (execution.getStatus() == null || (execution.getStatus() != 0 && execution.getStatus() != 1)){
            log.info("[GraphEngine] 实例已处于终态，跳过执行: id={}, status={}", executionId, execution.getStatus());
            return execution;
        }
        if (execution.getStatus() == 1) {
            log.info("[GraphEngine] 实例从人工审批挂起状态(status=1)唤醒恢复执行: id={}", executionId);
            execution.setStatus(0);
        }
        //得到当前所在节点的id；
        String currentCode = execution.getCurrentNodeCode();
        //得到当前模板id
        Long graId = execution.getGraphId();
        //如果说当前节点是start起点
        if("START".equalsIgnoreCase(currentCode)){
            //遍历所有来自起点的边
            List<AiGraphEdge> edges = edgeMapper.selectListByGraphId(graId).stream()
                    .filter(t->"START".equalsIgnoreCase(t.getFromNodeCode()))
                    .toList();
            if (CollUtil.isEmpty(edges)) {
                log.error("[GraphEngine] 工作流缺少从 START 出发的有效连线: graphId={}", edges);
                execution.setStatus(3); // 失败
                executionMapper.updateById(execution);
                return execution;
            }
            //得到当前节点
            currentCode = edges.get(0).getToNodeCode();
            execution.setCurrentNodeCode(currentCode);
        }
        //前面得到的是当前节点的id，现在要得到完整的节点，包含所有节点信息
        final String targetNodeCode = currentCode;
        List<AiGraphNode> allNodes = nodeMapper.selectListByGraphId(graId);
        AiGraphNode currentNode = allNodes.stream()
                .filter(n -> targetNodeCode.equalsIgnoreCase(n.getNodeCode()))
                .findFirst()
                .orElse(null);
        if (currentNode == null) {
            log.error("[GraphEngine] 未找到当前节点配置: graphId={}, nodeCode={}", graId, targetNodeCode);
            execution.setStatus(3); // 失败
            executionMapper.updateById(execution);
            return execution;
        }

        log.info("[GraphEngine] 调度节点开始执行: executionId={}, nodeCode={}, type={}",
                executionId, currentNode.getNodeCode(), currentNode.getType());

        //把json上下文转化为对象
        Map<String,Object> workspace = parseJsonToMap(execution.getStateData());

        //执行当前节点的业务逻辑,得到原始输出
        Map<String,Object> stepoutput = doExecutionNode(currentNode,workspace);
        //将原始输出放入工作区
        workspace.putAll(stepoutput);
        //然后标记一下最后执行的节点
        workspace.put("lastNode",currentNode.getNodeCode());
        //再把map转换为json
        String uqdateStateJson = mapToJson(workspace);
       //构造数据快照
        AiGraphCheckpoint checkpoint = AiGraphCheckpoint.builder()
                .executionId(executionId)
                .nodeCode(currentCode)
                .stateSnapshot(uqdateStateJson)
                .creator(String.valueOf(execution.getUserId()))
                .createTime(LocalDateTime.now())
                .build();
        //保存落库
        checkpointMapper.insert(checkpoint);
        log.info("[GraphEngine] 步骤检查点快照落盘成功: checkpointId={}", checkpoint.getId());

        //接下来要得到下一个节点，先取出这个模板的所有边
        List<AiGraphEdge> edges = edgeMapper.selectListByGraphId(graId);
        //得到下一个节点
        String nextNodeCode = evaluateNextNode(edges, currentNode.getNodeCode(), workspace);
        log.info("[GraphEngine] 节点流转决策: {} -> {}", currentNode.getNodeCode(), nextNodeCode);

        //更新一下实例状态和工作区
        execution.setStateData(uqdateStateJson);

        // 检查节点配置中是否显式声明了 pauseForHuman: true (人机协同审批断点)
        Map<String, Object> nodeConfig = parseJsonToMap(currentNode.getConfigData());
        boolean pauseForHuman = Boolean.TRUE.equals(nodeConfig.get("pauseForHuman"));

        //判断一下下一个节点的状态，end就结束，pause就挂起
        if ("END".equalsIgnoreCase(nextNodeCode)) {
            execution.setCurrentNodeCode("END");
            execution.setStatus(2); // 2: 成功结束
            log.info("[GraphEngine] 工作流已到达终态 END: executionId={}", executionId);
        } else if ("PAUSED".equalsIgnoreCase(nextNodeCode)) {
            execution.setCurrentNodeCode(currentNode.getNodeCode());
            execution.setStatus(1); // 1: 等待人工审批/挂起
            log.info("[GraphEngine] 工作流命中审批挂起边: executionId={}", executionId);
        } else if (pauseForHuman) {
            execution.setCurrentNodeCode(nextNodeCode);
            execution.setStatus(1); // 1: 节点触发人工审批挂起，下一跳已指向 nextNodeCode，待 step 唤醒后直接执行下一跳
            log.info("[GraphEngine] 节点 [{}] 触发 pauseForHuman 人工审批挂起，下一跳节点: {}", currentNode.getNodeCode(), nextNodeCode);
        } else {
            execution.setCurrentNodeCode(nextNodeCode);
        }
        executionMapper.updateById(execution);
        return execution;
    }

    private String evaluateNextNode(List<AiGraphEdge> edges, String currentNodeCode, Map<String, Object> workspace) {
        //取出所有起点为当前节点的边
        List<AiGraphEdge> outboundEdges = edges.stream().
                filter(t->t.getFromNodeCode().equals(currentNodeCode))
                .toList();

        if (CollUtil.isEmpty(outboundEdges)) {
            log.info("[GraphEngine] 节点 [{}] 没有后续出边，默认到达 END", currentNodeCode);
            return "END";
        }

        //spel引擎会根据输入的条件表达式去匹配Map（这里就是workspace上下文）里的数据，然后进行条件判断来输出true，false。、
        StandardEvaluationContext spelContext = new StandardEvaluationContext();
        //注册workspace到spelcontext,条件表达式里面有context,state，就知道我要去workspace去找相应的值
        spelContext.setVariable("context",workspace);
        spelContext.setVariable("state", workspace);
        spelContext.setVariables(workspace);

        AiGraphEdge defaultEdge = null;
        //遍历每一条出边
        for(AiGraphEdge edge : outboundEdges){
            //如果是条件边
            if ("CONDITIONAL".equalsIgnoreCase(edge.getConditionType())
                    && StrUtil.isNotBlank(edge.getConditionExpression())){
                try{
                    Expression expression = spelParser.parseExpression(edge.getConditionExpression());
                    Boolean match = expression.getValue(spelContext,Boolean.class);
                    if (Boolean.TRUE.equals(match)) {
                        return edge.getToNodeCode();
                    }
                }catch(Exception e){
                    log.error("[GraphEngine] 评估边 SpEL 表达式失败: edgeId={}, expr={}",
                            edge.getId(), edge.getConditionExpression(), e);
                }
            }else if (defaultEdge == null) {
                // 记录默认兜底边
                defaultEdge = edge;
            }

        } if (defaultEdge != null) {
            return defaultEdge.getToNodeCode();
        }
        return outboundEdges.get(0).getToNodeCode();
    }

    private Map<String, Object> doExecutionNode(AiGraphNode currentNode, Map<String, Object> workspace) {
        Map<String,Object> output  = new HashMap<>();
        //拿到当前节点的类型，后续根据节点的类型去执行不同 的操作
        String NodeType = StrUtil.blankToDefault(currentNode.getType(),"CODE").toUpperCase();
        //拿到节点的相关配置，包括，工具名，工具入参，写进工作区时用什么名字outputkey
        Map<String, Object> nodeConfig = parseJsonToMap(currentNode.getConfigData());
        String customOutputKey = nodeConfig.get("outputKey") != null ? String.valueOf(nodeConfig.get("outputKey")) : null;

        if("AGENT".equals(NodeType)||"LLM".equals(NodeType)&&currentNode.getRoleId()!=null){
            AiChatRole role = chatRoleMapper != null ? chatRoleMapper.selectById(currentNode.getRoleId()):null;
            if(role!=null) {
                String systemPropmt = StrUtil.blankToDefault(role.getSystemMessage(), "你是一名专业的业务助理");
                String userMessage = "【当前共享工作区数据】\n" + mapToJson(workspace) + "\n\n请根据你的专业职责处理并输出核心结论。";

                String replyText;
                if (chatModel != null && chatModel.isPresent()) {
                    try {
                        Prompt prompt = new Prompt(List.of(
                                new SystemMessage(systemPropmt),
                                new UserMessage(userMessage)
                        ));
                        replyText = chatModel.get().call(prompt).getResult().getOutput().getText();
                    } catch (Exception e) {
                        log.warn("[GraphEngine] 调度大模型异常，进入兜底模拟结果: {}", e.getMessage());
                        replyText = "【模拟执行结果】角色 [" + role.getName() + "] 成功分析并处理了工作区数据。";
                    }
                } else {
                    replyText = "【本地离线模拟】角色 [" + role.getName() + "] 已经就绪并完成处理。";
                    output.put(StrUtil.blankToDefault(customOutputKey, currentNode.getNodeCode() + "_result"), replyText);
                }
            }
        }else if("TOOL".equals(NodeType)){
            String toolName = nodeConfig.get("toolName") != null ?String.valueOf(nodeConfig.get("toolName")) : currentNode.getNodeCode();
            String toolInput = nodeConfig.get("toolInput") != null ? String.valueOf(nodeConfig.get("toolInput")) : mapToJson(workspace);
            String toolResult;
            if (toolCallbackResolver != null && toolCallbackResolver.resolve(toolName) != null) {
                toolResult = toolCallbackResolver.resolve(toolName).call(toolInput);
            } else {
                toolResult = "【模拟工具调用】Tool [" + toolName + "] 执行完成";
            }
            output.put(StrUtil.blankToDefault(customOutputKey, currentNode.getNodeCode() + "_tool_result"), toolResult);
        }else if ("ROUTER".equals(NodeType) || "CONDITION".equals(NodeType)) {
            // 路由节点仅负责标记与透传
            output.put("_routedAt", System.currentTimeMillis());
        } else {
            // 默认 CODE 节点
            output.put(StrUtil.blankToDefault(customOutputKey, currentNode.getNodeCode() + "_output"), "Executed at " + LocalDateTime.now());
        }
        return output;
    }

    private String mapToJson(Map<String, Object> map) {
        try {
            return objectMapper.writeValueAsString(map);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Map<String, Object> parseJsonToMap(String json) {
        if (StrUtil.isBlank(json)) {
            return new HashMap<>();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("[GraphEngine] 反序列化工作区 JSON 失败: {}", json);
            return new HashMap<>();
        }
    }
    public AiGraphExecution runUntilEndOrPause(Long executionId, int maxSteps) {
        int steps = 0;
        AiGraphExecution execution = executionMapper.selectById(executionId);
        while (execution != null && execution.getStatus() == 0 && steps < maxSteps) {
            execution = excute(executionId);
            steps++;
        }
        if (steps >= maxSteps && execution != null && execution.getStatus() == 0) {
            log.warn("[GraphEngine] 工作流达到最大步数阈值熔断: executionId={}, steps={}", executionId, steps);
            execution.setStatus(3); // 熔断失败
            executionMapper.updateById(execution);
        }
        return execution;
    }
}
