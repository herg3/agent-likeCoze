package com.szb.agent.admin.service.plan;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.szb.agent.admin.common.enums.CommonStatusEnum;
import com.szb.agent.admin.domain.plan.PlanTask;
import com.szb.agent.admin.domain.plan.ReflectionResult;
import com.szb.agent.admin.domain.plan.SingleAgentPlanState;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.StreamingChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.security.core.parameters.P;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

@Slf4j
@Component
public class AutonomousReActExecutor {


    /** 🛡️ 防线 1A：外层全局最大循环步数（硬性熔断阈值，防死循环烧穿 Token） */
    private static final int MAX_GLOBAL_ITERATIONS = 10;

    /** 🛡️ 防线 1B：单个子任务允许的最大原地重试次数 */
    private static final int MAX_STEP_RETRIES = 3;

    private static final String PLANNER_PROMPT = """
            你是一位顶级的 AI 战略规划架构师（Planner）。
            请将用户的复杂目标拆解为 2 到 5 个逻辑严密、可按序执行的原子子任务。
            当前系统已挂载的可用 ReAct 工具集如下：
            %s
            
            【严格输出规范】：
            仅输出合法的 JSON 数组字符串，严禁包含 ```json 标记或多余解释！格式如下：
            [
              {
                "step": 1,
                "name": "清晰具体的单步执行目标",
                "toolName": "预期优先调用的工具名，若纯推理则填NONE",
                "acceptanceCriteria": "该步骤达标的明确验收标准"
              }
            ]
            """;
    private static final String REACT_EXECUTOR_PROMPT = """
            你是一位行动果断的 ReAct 特种执行官（Executor）。
            【用户全局目标】：%s
            【前序步骤已沉淀的核心事实摘要】：
            %s
            
            现在请你运用 ReAct（思考 Thought -> 调用工具 Action -> 观察结果 Observation）模式，
            专注完成以下【当前子任务】：
            - 步骤序号：Step %d
            - 任务内容：%s
            - 验收标准：%s
            请优先调用匹配的外部工具获取真实客观数据，严禁凭空捏造数据！
            """;

    private static final String REFLECTOR_PROMPT = """
            你是一位严苛的质量审查与动态重规划专家（Reflector / Critic）。
            【用户全局目标】：%s
            【前序已完成事实】：%s
            【刚刚执行的子任务】：Step %d - %s (验收标准：%s)
            【内层 ReAct 执行的实际产出】：%s
            【队列中剩余未执行的待办任务】：%s
            
            请严格以纯 JSON 对象格式输出审查结论（严禁包含 ```json 标记）：
            {
              "passed": true或false (产出是否真实有效并满足验收标准),
              "keyTakeaway": "将本步产出提炼为150字以内的核心事实摘要（保留关键数值与结论，剔除冗余报文）",
              "reason": "20字以内的简短审查评语",
              "goalAchievedEarly": true或false (现有全部事实是否已100%%足以回答用户全局目标),
              "needReplan": true或false (若本步新发现推翻了剩余待办任务的前提假设，需重规划则为true),
              "newRemainingTasks": [当needReplan为true时，输出替换后的剩余任务JSON数组；否则填[]]
            }
            """;
    private static final String SUMMARIZER_PROMPT = """
            你是一位首席报告总结官（Summarizer）。
            请严格基于以下自主执行过程中各步骤收集到的客观事实摘要，结构化、详实地回答用户的初始目标：
            
            【全链路执行事实账本】：
            %s
            """;

    @Resource
    private ToolCallbackResolver toolCallbackResolver;

    public Flux<String> excuteAutomousStreamWithCallbacks(
            String userGoal,
            String roleSystemPrompt,
            String memoryAndRagContext,
            List<ToolCallback> toolCallbacks,
            ChatOptions chatOptions,
            ChatModel chatModel,
            StreamingChatModel streamingChatModel
    ){
        return Flux.create(sink->{
            try{
                List<ToolCallback> tools = toolCallbacks != null ? toolCallbacks : Collections.emptyList();
                String toolCatalog = formatToolCatalog(tools);

                //初始化全局账本
                SingleAgentPlanState singleAgentPlanState = SingleAgentPlanState.builder()
                        .userGoal(userGoal)
                        .memoryContext(memoryAndRagContext)
                        .maxIterations(MAX_GLOBAL_ITERATIONS)
                .build();

                sink.next("> 💡 **[自主规划启动]** 正在结合上下文记忆拆解目标，制定全局执行计划...\n\n");
                List<PlanTask> planTasks=doPlan(singleAgentPlanState,toolCatalog,chatModel);
                singleAgentPlanState.setTaskPool(planTasks);

                // 🛡️ 防线 4：通过 SSE 实时向前端渲染任务清单
                StringBuilder planView = new StringBuilder("> 📋 **[已生成自主执行计划]** 共拆解为 " + planTasks.size() + " 个原子步骤：\n");
                for (PlanTask t : planTasks) {
                    planView.append(String.format("> - `Step %d` [%s]：%s *(拟调工具: %s | 验收标准: %s)*\n",
                            t.getStep(), t.getStatus(), t.getName(),
                            StrUtil.blankToDefault(t.getToolName(), "模型推理"),
                            StrUtil.blankToDefault(t.getAcceptanceCriteria(), "结果准确有效")));
                }
                planView.append("\n---\n\n");
                sink.next(planView.toString());

                //如果还有子任务，全局循环次数加1
                while (singleAgentPlanState.hasPendingTasks()) {
                    singleAgentPlanState.setCurrentIteration(singleAgentPlanState.getCurrentIteration() + 1);

                    //判断是否到达循环次数最大值
                    if (singleAgentPlanState.getCurrentIteration() > singleAgentPlanState.getMaxIterations()) {
                        log.warn("[AutonomousReActExecutor] 触发全局最大步数硬熔断 ({})\"", singleAgentPlanState.getMaxIterations());
                        sink.next(String.format("> ⚠️ **[安全护栏熔断]** 已达最大自主执行步数限制 (%d 步)，强制收敛并汇总已有结果...\n\n",
                                singleAgentPlanState.getMaxIterations()));
                        break;
                    }
                    PlanTask currentTask = singleAgentPlanState.getTaskPool().stream()
                            .filter(t -> "TODO".equalsIgnoreCase(t.getStatus()))
                            .findFirst().orElse(null);
                    if (currentTask == null) {
                        break;
                    }
                    currentTask.setStatus("RUNNING");
                    sink.next(String.format("> ⚙️ **[Step %d ReAct 引擎启动]** 正在思考并执行：%s...\n",
                            currentTask.getStep(), currentTask.getName()));
                    //
                    // 🛡️ 防线 2：仅提取前序步骤压缩后的 150 字高密度摘要，拒绝上下文爆舱
                    String completedFacts = singleAgentPlanState.buildCompletedFactsSummary();
                   //得到模型的原始输出
                    String rawObservation = executeInnerReActLoop(
                            singleAgentPlanState.getUserGoal(), completedFacts, currentTask,tools,chatOptions,chatModel
                    );
                    currentTask.setRawResult(rawObservation);

                    // 🔍 驱动【自我反思与动态重规划审查 (Reflector)】
                    ReflectionResult reflection = doReflect(
                           singleAgentPlanState.getUserGoal(), completedFacts, currentTask, singleAgentPlanState.getTaskPool(), chatModel);
                    currentTask.setReflection(reflection.getReason());
                    if (Boolean.TRUE.equals(reflection.getPassed())) {
                        currentTask.setStatus("DONE");
                        currentTask.setSummaryResult(StrUtil.blankToDefault(reflection.getKeyTakeaway(), rawObservation));
                        sink.next(String.format("> ✅ **[Step %d 验收通过]** %s\n> 📌 *本步核心结论：%s*\n\n",
                                currentTask.getStep(), reflection.getReason(), currentTask.getSummaryResult()));

                        // 检查是否提前达成全局目标 (Early Termination)
                        if (Boolean.TRUE.equals(reflection.getGoalAchievedEarly())) {
                            sink.next("> 🎯 **[目标提前达成]** 反思器确认现有事实已完全满足您的诉求，跳过剩余冗余步骤！\n\n");
                            break;
                        }

                        // 🛡️ 防线 3：动态重规划 (Dynamic Re-planning)
                        if (Boolean.TRUE.equals(reflection.getNeedReplan()) && CollUtil.isNotEmpty(reflection.getNewRemainingTasks())) {
                            replaceRemainingTodoTasks(singleAgentPlanState.getTaskPool(), reflection.getNewRemainingTasks());
                            sink.next("> 🔄 **[动态重规划触发]** 基于本步新发现的事实，智能体已自主重构后续待办计划！\n\n");
                        }
                    } else {
                        // 🛡️ 防线 1B：单步失败自愈重试与上限控制
                        if (currentTask.getRetryCount() < MAX_STEP_RETRIES) {
                            currentTask.setRetryCount(currentTask.getRetryCount() + 1);
                            currentTask.setStatus("TODO");
                            sink.next(String.format("> 🔄 **[Step %d 自愈重试]** 审查未通过（%s），正在发起第 %d 次修正重试...\n\n",
                                    currentTask.getStep(), reflection.getReason(), currentTask.getRetryCount()));
                        } else {
                            currentTask.setStatus("FAILED");
                            currentTask.setSummaryResult("执行失败已跳过：" + reflection.getReason());
                            sink.next(String.format("> ❌ **[Step %d 达到重试上限已跳过]** 原因：%s\n\n",
                                    currentTask.getStep(), reflection.getReason()));
                        }
                    }
                }
                sink.next("\"---\\n> \uD83C\uDFC1 **[自主任务全部完成]** 正在为您整合全链路客观事实并生成最终报告：\\n\\n\"");
                String allFactsLedger = singleAgentPlanState.buildCompletedFactsSummary();
                String finalSysPrompt = StrUtil.blankToDefault(roleSystemPrompt, "") + "\n\n"
                        + String.format(SUMMARIZER_PROMPT, allFactsLedger);


                Prompt summaryPrompt = new Prompt(List.of(
                        new SystemMessage(finalSysPrompt),
                        new UserMessage(userGoal)
                ));


                streamingChatModel.stream(summaryPrompt)
                        .doOnNext(resp->{
                            String chunk = resp.getResult().getOutput().getText();
                            if (StrUtil.isNotEmpty(chunk)) {
                                sink.next(chunk);
                            }
                        })
                        .doOnComplete(sink::complete)
                        .doOnError(sink::error)
                        .subscribe();

            }catch(Exception e){
                log.error("[AutonomousReActExecutor] 自主任务执行异常", e);
                sink.error(e);
            }
        });
    }

    private void replaceRemainingTodoTasks(List<PlanTask> taskPool, List<PlanTask> newRemainingTasks) {
        taskPool.removeIf(t->"TODO".equalsIgnoreCase(t.getStatus()));
        int nextsept=taskPool.size()+1;
        for(PlanTask nt : newRemainingTasks) {
            nt.setStatus("TODO");
            nt.setStep(nextsept++);
            nt.setRetryCount(0);
            taskPool.add(nt);
        }

    }

    private ReflectionResult doReflect(String userGoal, String completedFacts, PlanTask currentTask, List<PlanTask> taskPool, ChatModel chatModel) {
        try {
            List<PlanTask> remain = taskPool.stream()
                    .filter(t->"TODO".equalsIgnoreCase(t.getStatus()))
                    .collect(Collectors.toList());
            String SystemPrompt = String.format(REFLECTOR_PROMPT,
                    userGoal,
                    StrUtil.blankToDefault(completedFacts,"无"),
                    currentTask.getStep(),
                    currentTask.getName(),
                    StrUtil.blankToDefault(currentTask.getAcceptanceCriteria(),"结果有效"),
                    StrUtil.maxLength(currentTask.getRawResult(),1500),
                    JSONUtil.toJsonStr(remain));
            String rawJson = chatModel.call(new Prompt(List.of(
                    new SystemMessage(SystemPrompt),
                    new UserMessage("请输出审查结论")
            ))).getResult().getOutput().getText();

            ReflectionResult parsed = JSONUtil.toBean(cleanJson(rawJson),ReflectionResult.class);
            if (parsed == null || parsed.getPassed() == null) {
                return defaultPassReflection(currentTask);
            }
            return parsed;
        }catch(Exception e) {
            return defaultPassReflection(currentTask);
        }
    }
    private ReflectionResult defaultPassReflection(PlanTask currentTask) {
        return ReflectionResult.builder()
                .passed(true)
                .keyTakeaway(StrUtil.maxLength(currentTask.getRawResult(), 180))
                .reason("执行完成")
                .goalAchievedEarly(false)
                .needReplan(false)
                .build();
    }

    private List<PlanTask> doPlan(SingleAgentPlanState state, String toolCatalog, ChatModel chatModel) {
        try {
            String sysPrompt = String.format(PLANNER_PROMPT, toolCatalog);
            String userMsg = StrUtil.isNotBlank(state.getMemoryContext())
                    ? "【历史记忆与知识背景】：\n" + state.getMemoryContext() + "\n\n【用户当前目标】：\n" + state.getUserGoal()
                    : state.getUserGoal();

            String rawJson = chatModel.call(new Prompt(List.of(
                    new SystemMessage(sysPrompt),
                    new UserMessage(userMsg)
            ))).getResult().getOutput().getText();

            List<PlanTask> tasks = JSONUtil.toList(cleanJson(rawJson), PlanTask.class);
            if (CollUtil.isEmpty(tasks)) {
                return List.of(PlanTask.builder().step(1).name(state.getUserGoal()).toolName("NONE").status("TODO").retryCount(0).build());
            }
            int idx = 1;
            for (PlanTask t : tasks) {
                if (t.getStep() == null) {
                    t.setStep(idx);
                }
                idx++;
                t.setStatus("TODO");
                t.setRetryCount(0);
            }
            return tasks;
        } catch (Exception e) {
            log.warn("[AutonomousReActExecutor] 规划 JSON 解析降级为单步任务", e);
            return List.of(PlanTask.builder().step(1).name(state.getUserGoal()).toolName("NONE").status("TODO").retryCount(0).build());
        }
    }

    /**
     * 核心方法：驱动内层 ReAct 循环（基于 Spring AI ToolCallingChatOptions 自动完成 Thought -> Action -> Observation）
     */
    private String executeInnerReActLoop(String userGoal, String completedFacts, PlanTask currentTask,
                                         List<ToolCallback> availableTools, ChatOptions customChatOptions,
                                         ChatModel chatModel) {
        try {
            String sysPrompt = String.format(AutonomousReActExecutor.REACT_EXECUTOR_PROMPT,
                    userGoal,
                    StrUtil.blankToDefault(completedFacts, "（当前为第 1 步，尚无前序事实）"),
                    currentTask.getStep(),
                    currentTask.getName(),
                    StrUtil.blankToDefault(currentTask.getAcceptanceCriteria(), "获取准确结果"));

            ChatOptions options = customChatOptions != null ? customChatOptions :
                    ToolCallingChatOptions.builder()
                            .toolCallbacks(availableTools != null ? availableTools : Collections.emptyList())
                            .build();

            Prompt reactPrompt = new Prompt(
                    List.of(
                            new SystemMessage(sysPrompt),
                            new UserMessage("请立即开始执行 Step " + currentTask.getStep() + "：" + currentTask.getName())
                    ),
                    options
            );

            return chatModel.call(reactPrompt).getResult().getOutput().getText();
        } catch (Exception e) {
            log.error("[AutonomousReActExecutor] Step {} 内层 ReAct 执行异常", currentTask.getStep(), e);
            return "工具或模型调用异常: " + e.getMessage();
        }
    }

    private String cleanJson(String text) {
            if (StrUtil.isBlank(text)) {
                return "[]";
            }
            return text.replaceAll("(?s)^\\s*```(?:json)?\\s*", "")
                    .replaceAll("(?s)\\s*```\\s*$", "")
                    .trim();
        }

    private String formatToolCatalog(List<ToolCallback> tools) {
            if (CollUtil.isEmpty(tools)) {
                return "（当前未挂载外部工具，请依靠模型自身推理）";
            }
            return tools.stream()
                    .filter(t -> t != null && t.getToolDefinition() != null)
                    .map(t -> String.format("- `%s`：%s", t.getToolDefinition().name(), t.getToolDefinition().description()))
                    .collect(Collectors.joining("\n"));
        }
}





