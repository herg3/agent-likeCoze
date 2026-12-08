package com.szb.agent.admin.tool;

import com.szb.agent.admin.domain.AiTrace;
import com.szb.agent.admin.service.TraceRecorder;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.function.Supplier;

/**
 * 工具调用 Trace 装饰器
 * <p>
 * 包一层 ToolCallback，在每次工具调用前后记录：工具名、耗时、成功/失败、异常信息。
 * 解决"工具调用是黑盒"的问题——出问题时能查到工具到底调没调、在哪一步失败。
 * <p>
 * 关键：必须同时重写 {@code call(String)} 和 {@code call(String, ToolContext)}——
 * 依赖 ToolContext 的工具（如记忆检索工具要从上下文取 conversationId）走后者，
 * 若只实现前者会导致 ToolContext 丢失、工具取不到参数而失败。
 */
public class ToolTraceWrapper implements ToolCallback {

    private final ToolCallback delegate;
    private final TraceRecorder recorder;

    public ToolTraceWrapper(ToolCallback delegate, TraceRecorder recorder) {
        this.delegate = delegate;
        this.recorder = recorder;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public String call(String input) {
        return doCall(() -> delegate.call(input));
    }

    @Override
    public String call(String input, ToolContext toolContext) {
        // 转发 ToolContext，避免依赖上下文的工具（记忆检索等）丢失参数
        return doCall(() -> delegate.call(input, toolContext));
    }

    private String doCall(Supplier<String> action) {
        long start = System.currentTimeMillis();
        String toolName = getToolDefinition().name();
        String result;
        int status = 1;
        String err = null;
        try {
            result = action.get();
        } catch (Exception e) {
            result = "工具执行异常: " + e.getMessage();
            status = 2;
            err = e.getMessage();
        }
        try {
            recorder.record(AiTrace.builder()
                    .traceId("tool-" + toolName + "-" + System.currentTimeMillis())
                    .type("tool_call")
                    .model(toolName)
                    .status(status)
                    .costMs(System.currentTimeMillis() - start)
                    .errorMsg(err)
                    .build());
        } catch (Exception ignored) {
            // trace 记录失败不影响工具返回
        }
        return result;
    }
}
