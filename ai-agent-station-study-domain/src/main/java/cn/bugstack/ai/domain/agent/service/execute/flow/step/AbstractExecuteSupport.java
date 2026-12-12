package cn.bugstack.ai.domain.agent.service.execute.flow.step;

import cn.bugstack.ai.domain.agent.adapter.repository.IAgentRepository;
import cn.bugstack.ai.domain.agent.model.entity.AutoAgentExecuteResultEntity;
import cn.bugstack.ai.domain.agent.model.entity.ExecuteCommandEntity;
import cn.bugstack.ai.domain.agent.model.valobj.enums.AiAgentEnumVO;
import cn.bugstack.ai.domain.agent.service.execute.common.ExecutorToolCatalog;
import cn.bugstack.ai.domain.agent.service.execute.common.StreamingRetryPolicy;
import cn.bugstack.ai.domain.agent.service.execute.common.LlmCallContext;
import cn.bugstack.ai.domain.agent.service.execute.common.LlmCallGateway;
import cn.bugstack.ai.domain.agent.service.execute.common.LlmObservationRecorder;
import cn.bugstack.ai.domain.agent.service.execute.flow.step.factory.DefaultFlowAgentExecuteStrategyFactory;
import cn.bugstack.ai.domain.agent.service.memory.working.IWorkingMemoryService;
import cn.bugstack.ai.domain.agent.service.router.AgentToolRegistry;
import cn.bugstack.ai.domain.agent.service.router.McpToolCatalogService;
import cn.bugstack.ai.domain.agent.service.security.OutputModerationFilter;

import cn.bugstack.wrench.design.framework.tree.AbstractMultiThreadStrategyRouter;
import com.alibaba.fastjson.JSON;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;
import org.springframework.context.ApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 抽象类
 *
 * @author xiaofuge bugstack.cn @小傅哥
 * 2025/8/24 14:28
 */
public abstract class AbstractExecuteSupport extends AbstractMultiThreadStrategyRouter<ExecuteCommandEntity, DefaultFlowAgentExecuteStrategyFactory.DynamicContext, String> {

    private final Logger log = LoggerFactory.getLogger(AbstractExecuteSupport.class);

    @Resource
    protected ApplicationContext applicationContext;

    @Resource
    protected IAgentRepository repository;

    /**
     * LLM 调用必须经 Gateway 走 Spring 代理，否则 @Retry/@CircuitBreaker 被自调用绕开。
     * 亮点 4 Part B：Resilience4j 容错在此生效。
     */
    @Resource
    protected LlmCallGateway llmCallGateway;

    /**
     * 亮点 4 Part D：每次 LLM 调用后把 latency / tokens / outcome 埋到 Micrometer，
     * 经 /actuator/prometheus 端点被 Prometheus 拉走。
     */
    @Resource
    protected LlmObservationRecorder llmObservationRecorder;

    /** P1.2.2：Working Memory 旁路镜像；默认 NoopWorkingMemoryService，开关打开后切 Redis 实现 */
    @Resource
    protected IWorkingMemoryService workingMemory;

    @Resource
    protected AgentToolRegistry dynamicAgentToolRegistry;

    @Resource
    protected McpToolCatalogService dynamicMcpToolCatalogService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    protected cn.bugstack.ai.domain.agent.service.execute.snapshot.RunSnapshotService runSnapshotService;

    /** ask_user 人工补充 gate；用于判断「非执行步元工具豁免」提示是否提及 ask_user（功能关则不提，免幻觉）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    protected cn.bugstack.ai.domain.agent.service.security.UserInputGate userInputGate;

    /** request_tool 开关；与 {@link #dynamicMcpToolCatalogService} 同时具备才在豁免提示里提及 request_tool。 */
    @org.springframework.beans.factory.annotation.Value("${agent.request-tool.enabled:false}")
    protected boolean requestToolEnabled;

    /** P2.4 13.2 Token Budget：每步最大输出 token 数（0=不限） */
    @org.springframework.beans.factory.annotation.Value("${agent.token-budget.step1-max-tokens:0}")
    protected int step1MaxTokens;
    @org.springframework.beans.factory.annotation.Value("${agent.token-budget.step2-max-tokens:0}")
    protected int step2MaxTokens;
    @org.springframework.beans.factory.annotation.Value("${agent.token-budget.step3-max-tokens:0}")
    protected int step3MaxTokens;
    @org.springframework.beans.factory.annotation.Value("${agent.token-budget.step4-max-tokens:0}")
    protected int step4MaxTokens;

    public static final String CHAT_MEMORY_CONVERSATION_ID_KEY = "chat_memory_conversation_id";
    public static final String CHAT_MEMORY_RETRIEVE_SIZE_KEY = "chat_memory_response_size";
    public static final String LTM_RETRIEVAL_QUERY_KEY = "ltm_retrieval_query";
    public static final String FLOW_TOOL_CATALOG_V1_KEY = "flow.toolCatalog.v1";
    public static final String FLOW_TOOL_CATALOG_V2_KEY = "flow.toolCatalog.v2";
    public static final String FLOW_TOOL_CATALOG_V3_KEY = "flow.toolCatalog.v3";

    /** Appended as a trusted system message without replacing the user's configured node persona. */
    protected static final String FLOW_READ_ONLY_TOOL_PROTOCOL = """
            【当前 FLOW 分析/规划阶段的工具协议】
            本轮只读取运行时提供的已授权工具目录，分析能力或制定计划，不装载、连接、试调用任何业务工具。
            本轮不开放 request_tool。已有节点提示词中“允许/必须 request_tool”或“先装载再分析”的旧说明不适用于本轮；不要发起或模拟这种调用。
            目录中的工具即使未装载，也可以按其真实名称规划；未知、缺失或省略的能力明确标记待执行阶段发现，不编造工具名称或查询结果。
            实际执行步骤会按需装载并调用工具。仅在本轮确实提供 ask_user 且缺少必要用户信息时才使用它，已补充的信息直接复用。
            文档与表格交付由执行或最终整理阶段的内置 create_artifact 完成（以该阶段实际工具列表为准），不需要搜索文件写入 MCP，也不要让用户手动复制到产物页；当前分析/规划阶段不保存产物。
            保留用户配置的领域角色、业务目标和回答风格；当前协议只规定本阶段的工具行为。
            """;

    protected List<ToolCallback> resolveAgentDynamicToolCallbacks(ExecuteCommandEntity requestParameter, String clientId) {
        if (requestParameter == null || clientId == null || dynamicMcpToolCatalogService == null) {
            return List.of();
        }
        return dynamicMcpToolCatalogService.resolveDynamicToolCallbacks(requestParameter.getRunId(), requestParameter.getSessionId(), clientId,
                dynamicMcpToolCatalogService.needsFor(requestParameter.getSessionId()), effectiveInitialTask(requestParameter),
                dynamicAgentToolRegistry != null ? dynamicAgentToolRegistry.getTools(clientId) : List.of());
    }

    /**
     * 构造 per-request 工具回调数组 = 该 client 常驻工具 + 路由动态补充工具的并集。
     * <p>Spring AI 的 per-request toolCallbacks 非空时会整体替换常驻工具，必须把常驻工具一并带上，
     * 否则补了动态工具反而把 agent 自己的工具挤掉（见 {@link AgentToolRegistry#combineWithResident}）。
     */
    protected ToolCallback[] toRequestToolCallbacks(String clientId, List<ToolCallback> dynamicToolCallbacks) {
        List<ToolCallback> combined = dynamicAgentToolRegistry != null
                ? dynamicAgentToolRegistry.combineWithResident(clientId, dynamicToolCallbacks)
                : dynamicToolCallbacks;
        return combined.toArray(new ToolCallback[0]);
    }

    protected ExecutorToolCatalog snapshotExecutorToolCatalog(String clientId,
                                                              List<ToolCallback> dynamicToolCallbacks,
                                                              int snapshotVersion) {
        List<ToolCallback> resident = dynamicAgentToolRegistry != null
                ? dynamicAgentToolRegistry.getToolCallbacks(clientId)
                : List.of();
        return ExecutorToolCatalog.from(resident, dynamicToolCallbacks, snapshotVersion);
    }

    protected ExecutorToolCatalog storeExecutorToolCatalogSnapshot(
            DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
            String key,
            String clientId,
            List<ToolCallback> dynamicToolCallbacks,
            int snapshotVersion) {
        ExecutorToolCatalog catalog = snapshotExecutorToolCatalog(clientId, dynamicToolCallbacks, snapshotVersion);
        if (dynamicContext != null) dynamicContext.setValue(key, catalog);
        log.info("[ExecutorToolCatalog] snapshot key={} version={} clientId={} tools={}",
                key, catalog.snapshotVersion(), clientId, catalog.toolNames());
        return catalog;
    }

    protected List<String> compareExecutorToolCatalogLineage(
            DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
            String previousKey,
            ExecutorToolCatalog current) {
        if (dynamicContext == null || current == null) return List.of();
        ExecutorToolCatalog previous = dynamicContext.getValue(previousKey);
        return current.missingOrChangedFrom(previous);
    }

    /**
     * 非执行步「除元工具外不执行」豁免提示：仅在对应功能<b>实际开启</b>时才提及该元工具，
     * 避免功能在配置里被关闭时仍提示模型可用 → 诱发对未广播工具的幻觉调用。两者都关返回空串（零注入）。
     * <p>用法：拼到分析/规划等非执行步 prompt 末尾即可，与 {@code RobustToolCallingManager.resolveToolDefinitions}
     * 实际广播 ask_user/request_tool 的条件保持同源（gate.enabled / requestToolEnabled）。
     */
    protected String metaToolPromptHint(String sessionId) {
        return metaToolPromptHint(cn.bugstack.ai.domain.agent.service.execute.common.ToolCapabilityProfile.ALL, sessionId);
    }

    /** P1-A1：提示层与结构门读取同一 profile，禁止宣传本阶段未授权的元工具。 */
    protected String metaToolPromptHint(
            cn.bugstack.ai.domain.agent.service.execute.common.ToolCapabilityProfile profile, String sessionId) {
        // ask_user 的提示条件必须与实际广播条件一致：广播除 isEnabled() 外还看本会话剩余额度 remainingFor>0
        //（见 RobustToolCallingManager.askUserAvailable），否则额度用尽后 prompt 仍说"可用"但请求里不广播该工具 → 幻觉调用。
        boolean askOn = profile != null
                && profile.allows(cn.bugstack.ai.domain.agent.service.execute.common.ToolCapability.ASK_USER)
                && userInputGate != null && userInputGate.isEnabled()
                && userInputGate.remainingFor(sessionId) > 0;
        boolean reqOn = profile != null
                && profile.allows(cn.bugstack.ai.domain.agent.service.execute.common.ToolCapability.REQUEST_TOOL)
                && requestToolEnabled && dynamicMcpToolCatalogService != null;
        if (!askOn && !reqOn) return "";
        return cn.bugstack.ai.domain.agent.service.prompt.RuntimeToolPromptComposer
                .renderMetaToolHint(askOn, reqOn);
    }

    protected String renderToolRuntimeForPrompt(ExecutorToolCatalog catalog, String clientId) {
        return renderToolRuntimeForPrompt(catalog, clientId,
                cn.bugstack.ai.domain.agent.service.execute.common.ToolCapabilityPolicies.FLOW_STEP1_TOOL_ANALYSIS);
    }

    protected String renderToolRuntimeForPrompt(ExecutorToolCatalog catalog, String clientId,
            cn.bugstack.ai.domain.agent.service.execute.common.ToolCapabilityProfile profile) {
        String rendered = cn.bugstack.ai.domain.agent.service.prompt.RuntimeToolPromptComposer.renderToolRuntime(catalog);
        String bound = dynamicMcpToolCatalogService==null?"":dynamicMcpToolCatalogService.describeBoundMcpCapabilities(clientId);
        boolean discovery = requestToolEnabled && dynamicMcpToolCatalogService != null;
        boolean requestHere = discovery && profile != null
                && profile.allows(cn.bugstack.ai.domain.agent.service.execute.common.ToolCapability.REQUEST_TOOL);
        String discoveryHint = requestHere
                ? "当前已装载工具无法满足所需实时数据、联网信息或其他外部能力时，先调用 request_tool，在 needs 中描述所缺能力，装载真实工具后再调用；已有可用工具直接调用，不要用常识猜测替代查询。"
                : discovery && profile == cn.bugstack.ai.domain.agent.service.execute.common.ToolCapabilityProfile.CLARIFICATION_ONLY
                    ? "本阶段只分析或规划，不调用 request_tool；未列出的所需外部能力标为待发现，留待执行阶段按需装载和查询。"
                    : "本阶段未开放动态装载，请利用已有证据及实际提供的工具处理，缺少实时或外部数据时如实说明限制。";
        if (rendered != null && !rendered.isBlank()) return rendered + (bound==null?"":bound)
                + "\n" + discoveryHint;
        return "<tool_runtime>\n"
                + "  <no_tools client_id=\"" + escapeXml(clientId) + "\">"
                + "当前尚未装载业务 MCP 工具，不代表未配置或没有能力。"
                + discoveryHint + "不要虚构调用结果。"
                + "</no_tools>\n"
                + "</tool_runtime>" + (bound==null?"":bound);
    }

    private static String escapeXml(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    protected String buildLtmRetrievalQuery(ExecuteCommandEntity req, String stage) {
        if (req == null) return "";
        String message = effectiveInitialTask(req);
        if (message == null) message = "";
        return message;
    }

    protected String effectiveInitialTask(ExecuteCommandEntity req) {
        if (req == null) return "";
        String message = req.getMessage() == null ? "" : req.getMessage().trim();
        String redoContext = req.getRedoContextPrompt();
        if (redoContext == null || redoContext.isBlank()) {
            return message;
        }
        return redoContext.trim() + "\n\n【用户本次修订指令】\n" + message;
    }

    protected String effectiveTaskForStep(ExecuteCommandEntity req,
                                          DefaultFlowAgentExecuteStrategyFactory.DynamicContext ctx,
                                          int stepOrdinal) {
        String base = ctx != null && ctx.getCurrentTask() != null && !ctx.getCurrentTask().isBlank()
                ? ctx.getCurrentTask()
                : effectiveInitialTask(req);
        if (req == null || !matchesRedoTargetStep(req, stepOrdinal)) {
            return base;
        }
        String targetContext = req.getRedoTargetStepContextPrompt();
        if (targetContext == null || targetContext.isBlank()) {
            return base;
        }
        return base + "\n\n" + targetContext.trim();
    }

    protected boolean matchesRedoTargetStep(ExecuteCommandEntity req, int stepOrdinal) {
        Integer target = req == null ? null : req.getRedoFromStep();
        if (target == null) {
            return false;
        }
        if (stepOrdinal >= 4) {
            return target >= 4;
        }
        return target == stepOrdinal;
    }

    /**
     * 引导感知的 RAG/LTM 检索 query：优先用 currentTask（可能已被 {@link #foldSteerIntoCurrentTask} 折入引导），
     * 回退到原始 message。供 advisor 的 {@code ltm_retrieval_query} 参数——必须在 specBuilder lambda 里<b>每轮实时调用</b>，
     * 这样引导重跑时 RAG 才用新任务检索（修复"RAG 仍按原始问题检索"）。currentTask 始终是干净的用户任务，不含工具脚手架，
     * 契合 V041 给 RAG/LTM 喂干净问题的初衷。
     */
    protected String steerAwareRetrievalQuery(DefaultFlowAgentExecuteStrategyFactory.DynamicContext ctx, ExecuteCommandEntity req) {
        String task = ctx == null ? null : ctx.getCurrentTask();
        if (task != null && !task.isBlank()) return task;
        return buildLtmRetrievalQuery(req, null);
    }

    protected String appendCurrentTimeContext(String promptText) {
        String base = promptText == null ? "" : promptText;
        if (base.contains("【当前时间】")) return base;
        return base + "\n\n【当前时间】\n" + currentTimeForPrompt()
                + "\n涉及 today/今天/明天/最近/截止时间/时区等判断时，必须以这个时间为准。";
    }

    protected String currentTimeForPrompt() {
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault());
        return now.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX '['VV']'"));
    }

    @Override
    protected void multiThread(ExecuteCommandEntity requestParameter, DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext) throws ExecutionException, InterruptedException, TimeoutException {

    }

    protected ChatClient getChatClientByClientId(String clientId) {
        return getBean(AiAgentEnumVO.AI_CLIENT.getBeanName(clientId));
    }

    /**
     * 与 auto 策略镜像的 LLM 调用指标采集：stepName / model / tokens / latencyMs 写 MDC 触发 log.info，
     * LogstashEncoder 会把 MDC 序列化为顶级 JSON 字段，Kibana / observe 面板得以按模型/会话聚合。
     */
    protected String callChatClientWithLogging(Supplier<ChatClient.CallResponseSpec> specSupplier, String stepName, String promptText) {
        long start = System.currentTimeMillis();
        // 走 Gateway：@Retry + @CircuitBreaker 在这一跳生效；全部失败后返回 null，走下方原有的空值分支
        // 传 Supplier 是因为 Spring AI 的 CallResponseSpec 非幂等：每次重试必须 specSupplier.get() 造一个全新的
        ChatResponse response = llmCallGateway.call(specSupplier);
        long latency = System.currentTimeMillis() - start;

        // v1.3.1 (2026-05-14)：token/cost/cached 提取 + Prometheus/event_log/MDC→ES 写入统一由 LlmObservationRecorder 处理。
        // 只保留 model 给 ctx.model fallback；step 也 put 一次让同 step 内后续应用日志带 step 字段（recorder 内部会 restore）。
        String model = response != null && response.getMetadata() != null && response.getMetadata().getModel() != null
                ? response.getMetadata().getModel() : "";
        MDC.put("step", stepName);

        boolean success = response != null && response.getResult() != null && response.getResult().getOutput() != null;
        if (!success) {
            // failure 路径也送一次 recorder，让 Prometheus 的 outcome=failure 计数 + ES 留痕
            llmObservationRecorder.record(buildCallContext(stepName, promptText, null, model), response, latency,
                    new IllegalStateException("empty non-streaming response"));
            return null;
        }
        // P2.5 14.2 PII 脱敏 + 14.3 输出审核
        String text = response.getResult().getOutput().getText();
        llmObservationRecorder.record(buildCallContext(stepName, promptText, text, model), response, latency, null);
        text = OutputModerationFilter.check(text);
        return text;
    }

    protected <T> T getBean(String beanName) {
        return (T) applicationContext.getBean(beanName);
    }

    /**
     * P2.2.4 Step 取消支持：在 step 入口或 LLM 调用前检查客户端是否已断开。
     */
    protected void checkCancelled(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext) {
        if (dynamicContext.isCancelled() || Thread.currentThread().isInterrupted()) {
            log.info("[Cancel] 客户端已断开或执行被取消，跳过后续 step 执行");
            throw new CancellationException("SSE client disconnected or execution cancelled");
        }
    }

    /** Context key holding why the run stopped starting new steps (its budget or the daily quota). */
    protected static final String BUDGET_STOP_KEY = "budgetStopReason";

    /** Why this run should start no new phase, or null. */
    protected String budgetStop(ExecuteCommandEntity req) {
        return req == null ? null : cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry.reachedFor(req.getRunId());
    }

    /**
     * 立即回答路由钩子（flow）：finalizeRequested 置位时直接跳 Step4，由其顶部 finalizeNow 分支基于
     * "计划 + 已完成产出 + 半截思考"整合作答，短路剩余步骤。未置位返 null → 原流程逐字节不变。
     */
    protected String checkFinalizeRoute(ExecuteCommandEntity req,
                                        DefaultFlowAgentExecuteStrategyFactory.DynamicContext ctx) throws Exception {
        String budget = budgetStop(req);
        if (!ctx.isFinalizeRequested() && budget == null) return null;
        if (budget != null) {
            // Each Flow stage is a phase: with the budget used up, skip to Step4, which answers from what is done.
            ctx.setValue(BUDGET_STOP_KEY, budget);
            log.info("[Budget][flow] {} → 跳 Step4 基于已完成结果作答", budget);
        } else {
            log.info("[AnswerNow][flow] finalize requested → 跳 Step4 直接整合");
        }
        cn.bugstack.wrench.design.framework.tree.StrategyHandler<ExecuteCommandEntity,
                DefaultFlowAgentExecuteStrategyFactory.DynamicContext, String> step4 = getBean("step4ExecuteStepsNode");
        return step4.apply(req, ctx);
    }

    /**
     * 2026-05-20：把当前 step 末尾的 DynamicContext 演化写一行到独立 logger {@code step.transition}，→ ES。
     * <p>
     * 调用方约定：每个 Step 节点在 {@code return router(req, ctx)} 之前调一次，
     * 让 Kibana 按 traceId 排序就能看到 flow step1→2→3→4 之间 dataObjects 怎么接力。
     */
    protected void recordTransition(String fromStep, DefaultFlowAgentExecuteStrategyFactory.DynamicContext ctx) {
        if (ctx == null) return;
        cn.bugstack.ai.domain.agent.service.execute.common.StepTransitionRecorder.record(
                fromStep, ctx.getDataObjects(), ctx.getExecutionHistory(), ctx.getStep(), ctx.isCompleted());
    }

    /**
     * P1.2.3 多租户隔离：构建复合 conversationId = {tenantId}:{userId}:{sessionId}。
     * 与 auto 侧镜像，让不同租户/用户的对话天然隔离。
     */
    /**
     * V035 (2026-05-14)：构造事件日志 entry，自动从 MDC 提取 userId / tenantId / agentId / sessionId。
     */
    private LlmCallContext buildCallContext(String stepName, String promptText, String resultText,
            String model, DefaultFlowAgentExecuteStrategyFactory.DynamicContext context) {
        LlmCallContext call = buildCallContext(stepName, promptText, resultText, model);
        if (context != null) {
            call.setUserId(context.getValue("userId"));
            call.setTenantId(context.getValue("tenantId"));
            call.setAgentId(context.getValue("agentId"));
        }
        return call;
    }

    protected LlmCallContext buildCallContext(String stepName, String promptText, String resultText, String model) {
        return LlmCallContext.builder()
                .sessionId(firstNonBlank(MDC.get("sessionId"), MDC.get("requestId")))
                .runId(firstNonBlank(MDC.get("runId"), MDC.get("agent.run_id")))
                .userId(MDC.get("userId"))
                .tenantId(MDC.get("tenantId"))
                .agentId(MDC.get("agentId"))
                .stepName(stepName)
                .prompt(promptText)
                .resultText(resultText)
                .model(model)
                .build();
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        return b;
    }

    protected String buildConversationId(ExecuteCommandEntity req) {
        if (req == null) return null;
        String tid = req.getTenantId();
        String uid = req.getUserId();
        String sid = req.getSessionId();
        if (uid == null || uid.isBlank()) return sid;
        if (tid == null || tid.isBlank()) {
            return uid + ":" + sid;
        }
        return tid + ":" + uid + ":" + sid;
    }

    /**
     * P1.2.2 Working Memory 旁路写：把 step 关键产物镜像到 Redis（开关关闭时降级为 Noop）。
     * 与 auto 侧 {@code mirrorToWorkingMemory} 镜像；命名约定 {@code flow.step{N}.{name}}。
     */
    protected void mirrorToWorkingMemory(String sessionId, String key, Object value) {
        if (sessionId == null || sessionId.isBlank() || key == null) return;
        log.info("[WM] mirror sessionId={} key={} impl={} persistent={}",
                sessionId, key, workingMemory.getClass().getSimpleName(), workingMemory.isPersistent());
        workingMemory.put(sessionId, key, value);
    }

    /**
     * 通用的SSE结果发送方法
     * @param dynamicContext 动态上下文
     * @param result 要发送的结果实体
     */
    protected void sendSseResult(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
                                AutoAgentExecuteResultEntity result) {
        try {
            ResponseBodyEmitter emitter = dynamicContext.getValue("emitter");
            if (emitter != null) {
                // 过滤 <think> 思考块
                if (result.getContent() != null) {
                    result.setContent(cn.bugstack.ai.domain.agent.service.security.OutputFilter.stripThinkTags(result.getContent()));
                }
                recordSseResultSnapshot(dynamicContext, result);
                // 发送SSE格式的数据
                String sseData = "data: " + JSON.toJSONString(result) + "\n\n";
                // 并行 DAG 步骤共用一个 emitter，ResponseBodyEmitter.send 非线程安全 →
                // 同步写入避免两步的 SSE 帧字节交错（前端才能按 stepId 干净地分卡渲染）。
                synchronized (emitter) { emitter.send(sseData); }
            }
        } catch (IOException e) {
            log.error("发送SSE结果失败：{}", e.getMessage(), e);
        }
    }

    protected void recordSseResultSnapshot(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
                                           AutoAgentExecuteResultEntity result) {
        if (result == null || result.getContent() == null || result.getContent().isBlank()) {
            return;
        }
        String type = result.getType();
        if ("complete".equals(type)) {
            return;
        }
        if (result.getSubType() != null && !result.getSubType().isBlank()) {
            return;
        }
        String title = switch (type == null ? "" : type) {
            case "summary" -> "最终回答";
            case "execution" -> result.getStep() != null ? "执行步骤 " + result.getStep() : "执行步骤";
            case "supervision" -> "质量监督";
            case "error" -> "执行错误";
            default -> result.getStep() != null ? "Step " + result.getStep() : "运行结果";
        };
        String stepId = (type == null || type.isBlank() ? "result" : type) + ":" + (result.getStep() != null ? result.getStep() : "final");
        Integer stepNo = result.getStep();
        Integer currentFlowStep = dynamicContext.getStep();
        if ("execution".equals(type) && currentFlowStep != null && currentFlowStep == 4 && result.getStep() != null) {
            String content = result.getContent();
            if (content != null && content.contains("已完成所有规划步骤")) {
                return;
            }
            String planTitle = extractFlowStep4Title(content);
            stepId = "flow_step4_execute_step_" + result.getStep();
            title = "Step4_execute" + result.getStep() + (planTitle == null ? "" : " · " + planTitle);
            type = "flow_step4_execution";
            stepNo = result.getStep();
        }
        String status = "error".equals(type)
                ? cn.bugstack.ai.domain.agent.service.execute.snapshot.RunSnapshotService.STATUS_FAILED
                : cn.bugstack.ai.domain.agent.service.execute.snapshot.RunSnapshotService.STATUS_COMPLETED;
        recordRunStep(dynamicContext, stepId, title, type, stepNo, result.getContent(), status);
    }

    private String extractFlowStep4Title(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String marker = " 执行完成:";
        int index = content.indexOf(marker);
        if (index <= 0) {
            return null;
        }
        String title = content.substring(0, index).trim();
        return title.isBlank() ? null : title;
    }

    protected void recordRunStep(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
                                 String stepId,
                                 String title,
                                 String type,
                                 Integer stepNo,
                                 String content,
                                 String status) {
        if (runSnapshotService == null || dynamicContext == null || content == null || content.isBlank()) {
            return;
        }
        String runId = dynamicContext.getValue("runId");
        if (runId == null || runId.isBlank()) {
            runId = firstNonBlank(MDC.get("runId"), MDC.get("agent.run_id"));
        }
        java.util.List<cn.bugstack.ai.domain.agent.service.execute.snapshot.FlowOutputRef> refs =
                stepNo != null && ("flow_step4_execute_step_" + stepNo).equals(stepId)
                        && "COMPLETED".equals(status) ? dynamicContext.getValue("step" + stepNo + "Outputs") : null;
        if (refs == null || refs.isEmpty()) {
            runSnapshotService.recordStep(runId, stepId, title, type, stepNo, content, status);
        } else {
            runSnapshotService.recordStepWithOutputs(runId, stepId, title, type, stepNo, content, status, refs);
        }
    }

    protected String safeStepId(String value) {
        if (value == null || value.isBlank()) {
            return "untitled";
        }
        return value.trim().replaceAll("[^A-Za-z0-9_\\-\\u4e00-\\u9fa5]+", "_");
    }

    /** P2.7 16.2 Thinking Visualization 开关；与 auto 侧共用同一配置项 */
    @org.springframework.beans.factory.annotation.Value("${agent.thinking-vis.enabled:true}")
    protected boolean thinkingVisEnabled;

    /**
     * P2.7 16.2 Thinking Visualization：发送中间思考过程（event: thinking）。
     * 前端可监听该事件类型展示 Agent 内部推理流程。
     */
    protected void sendThinkingEvent(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
                                     String title, String content, String sessionId) {
        recordRunStep(dynamicContext, "thinking:" + safeStepId(title), title, "thinking", null, content,
                cn.bugstack.ai.domain.agent.service.execute.snapshot.RunSnapshotService.STATUS_COMPLETED);
        if (!thinkingVisEnabled) return;
        try {
            ResponseBodyEmitter emitter = dynamicContext.getValue("emitter");
            if (emitter != null) {
                Map<String, Object> thinking = new LinkedHashMap<>();
                thinking.put("title", title);
                thinking.put("content", content);
                thinking.put("sessionId", sessionId);
                thinking.put("timestamp", System.currentTimeMillis());
                emitter.send("event: thinking\ndata: " + JSON.toJSONString(thinking) + "\n\n");
            }
        } catch (IOException e) {
            log.debug("发送 thinking SSE 失败：{}", e.getMessage());
        }
    }

    // ==================== P2.7 16.1 Token-Level Streaming ====================

    @org.springframework.beans.factory.annotation.Value("${agent.token-streaming.enabled:false}")
    protected boolean tokenStreamingEnabled;

    /**
     * 发送单个 token 的 SSE 事件（event: token）。
     * stepId 区分多步流式输出归属，前端按 stepId 追加到对应 step 卡片。
     */
    protected void sendTokenEvent(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
                                   String token, String stepId, String sessionId) {
        try {
            ResponseBodyEmitter emitter = dynamicContext.getValue("emitter");
            if (emitter != null) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("token", token);
                payload.put("stepId", stepId);
                payload.put("sessionId", sessionId);
                payload.put("timestamp", System.currentTimeMillis());
                synchronized (emitter) { emitter.send("event: token\ndata: " + JSON.toJSONString(payload) + "\n\n"); }
            }
        } catch (IOException e) {
            log.debug("发送 token SSE 失败：{}", e.getMessage());
        }
    }

    /**
     * 2026-05-07 流式 UX：标记一个 step 开始（前端展开新卡片，开始接 token 流）
     */
    protected void sendStepStart(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
                                 String stepId, String displayName, String sessionId) {
        sendStepStart(dynamicContext, stepId, displayName, java.util.Collections.emptySet(), sessionId);
    }

    /**
     * 2026-05-07 DAG：携带依赖关系的 step_start，前端可显示"依赖步骤 X"标签。
     * @param dependsOn 当前 step 等待哪些 stepId 完成（执行时它们已经 done，传给前端是为了展示历史关系）
     */
    protected void sendStepStart(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
                                 String stepId, String displayName,
                                 java.util.Set<String> dependsOn, String sessionId) {
        try {
            ResponseBodyEmitter emitter = dynamicContext.getValue("emitter");
            if (emitter == null) return;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("stepId", stepId);
            payload.put("displayName", displayName);
            if (dependsOn != null && !dependsOn.isEmpty()) {
                payload.put("dependsOn", dependsOn);
            }
            payload.put("sessionId", sessionId);
            payload.put("timestamp", System.currentTimeMillis());
            synchronized (emitter) { emitter.send("event: step_start\ndata: " + JSON.toJSONString(payload) + "\n\n"); }
        } catch (IOException e) {
            log.debug("发送 step_start 失败：{}", e.getMessage());
        }
    }

    /**
     * 2026-05-07 流式 UX：标记一个 step 结束（前端把当前卡片折叠为 summary 一行）
     */
    protected void sendStepEnd(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
                               String stepId, String summary, String sessionId) {
        sendStepEnd(dynamicContext, stepId, summary, "completed", sessionId);
    }

    protected void sendStepEnd(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
                               String stepId, String summary, String status, String sessionId) {
        try {
            ResponseBodyEmitter emitter = dynamicContext.getValue("emitter");
            if (emitter == null) return;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("stepId", stepId);
            payload.put("summary", summary);
            payload.put("status", status);
            payload.put("sessionId", sessionId);
            payload.put("timestamp", System.currentTimeMillis());
            synchronized (emitter) { emitter.send("event: step_end\ndata: " + JSON.toJSONString(payload) + "\n\n"); }
        } catch (IOException e) {
            log.debug("发送 step_end 失败：{}", e.getMessage());
        }
    }

    /**
     * 2026-05-07 流式 UX 包装器：step_start → 流式调用 LLM → step_end。
     * 与 auto 侧 callStepWithStreaming 镜像。
     */
    protected String callStepWithStreaming(
            ChatClient.ChatClientRequestSpec spec,
            DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
            String stepId, String displayName, String promptText, String sessionId) {
        return callStepWithStreaming(spec, dynamicContext, stepId, displayName,
                java.util.Collections.emptySet(), null, promptText, sessionId);
    }

    protected String callStepWithStreaming(
            ChatClient.ChatClientRequestSpec spec,
            DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
            String stepId, String displayName,
            cn.bugstack.ai.domain.agent.service.execute.common.ToolCapabilityProfile profile,
            String promptText, String sessionId) {
        return callStepWithStreaming(spec, dynamicContext, stepId, displayName,
                java.util.Collections.emptySet(), profile, promptText, sessionId);
    }

    /**
     * 2026-05-07 DAG UX：在所有 step 真正开始执行前，先把所有步骤的"占位卡片"一次性广播给前端。
     * 前端立即把整张计划画出来，没轮到的 step 显示"等待依赖步骤完成"。
     */
    protected void sendStepPending(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
                                   String stepId, String displayName,
                                   java.util.Set<String> dependsOn, String sessionId) {
        try {
            ResponseBodyEmitter emitter = dynamicContext.getValue("emitter");
            if (emitter == null) return;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("stepId", stepId);
            payload.put("displayName", displayName);
            if (dependsOn != null && !dependsOn.isEmpty()) {
                payload.put("dependsOn", dependsOn);
            }
            payload.put("sessionId", sessionId);
            payload.put("timestamp", System.currentTimeMillis());
            emitter.send("event: step_pending\ndata: " + JSON.toJSONString(payload) + "\n\n");
        } catch (IOException e) {
            log.debug("发送 step_pending 失败：{}", e.getMessage());
        }
    }

    /** 2026-05-07 DAG：带依赖关系的版本 */
    protected String callStepWithStreaming(
            ChatClient.ChatClientRequestSpec spec,
            DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
            String stepId, String displayName, java.util.Set<String> dependsOn,
            String promptText, String sessionId) {
        return callStepWithStreaming(spec, dynamicContext, stepId, displayName, dependsOn, null, promptText, sessionId);
    }

    protected String callStepWithStreaming(
            ChatClient.ChatClientRequestSpec spec,
            DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
            String stepId, String displayName, java.util.Set<String> dependsOn,
            cn.bugstack.ai.domain.agent.service.execute.common.ToolCapabilityProfile profile,
            String promptText, String sessionId) {
        sendStepStart(dynamicContext, stepId, displayName, dependsOn, sessionId);
        // G1-C 修复：sessionId 注入 ToolContext，跟随调用流到 Reactor 工具执行线程（MDC 在那为空）。
        // MeteredToolCallback 优先从 ToolContext 取 sessionId 才能弹人工审批 / 发进度事件。
        // 用 final 局部变量而非重赋值参数：下方 spec::call 方法引用要求被捕获变量 effectively final。
        // stepLabel(displayName) 让 DAG 并行审批时前端能标注是哪个步骤要的许可。
        // 注：动态补挂的工具由各 step 节点通过 spec.options(OpenAiChatOptions.toolCallbacks(...)) 注入，这里不重复注入。
        log.info("[ToolCtxDiag][flow] step={} sessionId={} inject={}", stepId, sessionId, (sessionId != null && !sessionId.isBlank()));
        String runId = dynamicContext != null ? dynamicContext.getValue("runId") : null;
        java.util.Map<String, Object> toolContext = buildToolContext(sessionId, displayName, profile, runId);
        String toolUserId = dynamicContext != null ? dynamicContext.getValue("userId") : null;
        if (toolUserId != null && !toolUserId.isBlank()) toolContext.put("userId", toolUserId);
        String toolAgentId = dynamicContext != null ? dynamicContext.getValue("agentId") : null;
        if (toolAgentId != null && !toolAgentId.isBlank()) toolContext.put("agentId", toolAgentId);
        final ChatClient.ChatClientRequestSpec callSpec = toolContext.isEmpty() ? spec : spec.toolContext(toolContext);
        String result;
        boolean completed = false;
        try {
            if (tokenStreamingEnabled) {
                result = callChatClientWithTokenStreaming(callSpec, dynamicContext, stepId, promptText);
            } else {
                result = callChatClientWithLogging(callSpec::call, stepId, promptText);
            }
            completed = true;
        } finally {
            sendStepEnd(dynamicContext, stepId,
                    displayName + (completed ? " 已完成" : " 执行失败"),
                    completed ? "completed" : "failed",
                    sessionId);
        }
        return result;
    }

    /**
     * 构建注入到 Spring AI ToolContext 的 map：sessionId（工具线程查 SSE 通道）+ stepLabel（DAG 并行审批区分步骤）。
     * 用 HashMap 而非 Map.of —— stepLabel 可能为 null，Map.of 不允许 null value。
     */
    protected static java.util.Map<String, Object> buildToolContext(String sessionId, String stepLabel) {
        return buildToolContext(sessionId, stepLabel, null);
    }

    protected static java.util.Map<String, Object> buildToolContext(
            String sessionId, String stepLabel,
            cn.bugstack.ai.domain.agent.service.execute.common.ToolCapabilityProfile profile) {
        return buildToolContext(sessionId, stepLabel, profile, null);
    }

    protected static java.util.Map<String, Object> buildToolContext(
            String sessionId, String stepLabel,
            cn.bugstack.ai.domain.agent.service.execute.common.ToolCapabilityProfile profile,
            String runId) {
        java.util.Map<String, Object> tc = new java.util.HashMap<>();
        if (sessionId != null && !sessionId.isBlank()) tc.put("sessionId", sessionId);
        String userId = MDC.get("userId");
        if (userId != null && !userId.isBlank()) tc.put("userId", userId);
        String agentId = MDC.get("agentId");
        if (agentId != null && !agentId.isBlank()) tc.put("agentId", agentId);
        if (runId != null && !runId.isBlank()) tc.put("agent.run_id", runId);
        if (stepLabel != null && !stepLabel.isBlank()) tc.put("stepLabel", stepLabel);
        cn.bugstack.ai.domain.agent.service.execute.common.ToolCapabilities.put(tc, profile);
        return tc;
    }

    /**
     * 引导回复（steer）包装器（flow）：在 {@link #callStepWithStreaming} 外套"被引导打断就重做本步"的循环。
     * 语义同 auto：折入"上轮思考+上轮半截+新想法"重跑本步，思考不关、工具/模式不变。不触发时零影响。
     * flow 进 step4 执行阶段不调用本方法（前端禁引导 + 后端不消费 steerIdea），只在 step1/step2 用。
     * <p><b>basePrompt 是 {@link Supplier}，每轮重新求值</b>：引导触发时先 {@link #foldSteerIntoCurrentTask} 把引导折进
     * currentTask，再调 supplier 用<b>更新后的 currentTask</b> 重建本步 prompt。否则重跑会继续用引导前固化的旧 prompt
     * （= 本步仍按原始问题执行，下游/RAG 却已换新——用户实测到的不一致）。
     */
    protected String callStepWithSteer(
            java.util.function.Function<String, ChatClient.ChatClientRequestSpec> specBuilder,
            DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
            String stepId, String displayName,
            java.util.function.Supplier<String> basePromptSupplier, String sessionId) {
        return callStepWithSteer(specBuilder, dynamicContext, stepId, displayName, null, basePromptSupplier, sessionId);
    }

    protected String callStepWithSteer(
            java.util.function.Function<String, ChatClient.ChatClientRequestSpec> specBuilder,
            DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
            String stepId, String displayName,
            cn.bugstack.ai.domain.agent.service.execute.common.ToolCapabilityProfile profile,
            java.util.function.Supplier<String> basePromptSupplier, String sessionId) {
        String prompt = basePromptSupplier.get();
        String prevPartial = null, prevReasoning = null;
        String result = null;
        int rounds = 0;
        while (true) {
            String idea = steerEnabled ? dynamicContext.drainSteerIdea() : null;
            if (idea != null && !idea.isBlank()) {
                foldSteerIntoCurrentTask(dynamicContext, idea);
                String rebuilt = basePromptSupplier.get();
                prompt = buildSteerPrompt(rebuilt, idea, prevPartial, prevReasoning);
                writeSteerMarker(sessionId, stepId, idea, prompt);
                log.info("[Steer][flow] 重做本步 step={} round={} ideaLen={}", stepId, rounds + 1, idea.length());
            }
            // 立即回答/取消若在「引导断旧流 → 起新重做流」的空窗里被点（那一发 fireCancelTrigger 打在已消费的旧触发器上成了
            // no-op），这里在起新流前拦下：不再跑这条重做流（否则它会整条跑完，让立即回答/取消看起来没反应）。引导内容此时
            // 已折进持久 steerSupplement、半截思考在 ReasoningContentFilter，上层据 finalizeRequested 跳 finalize 时会捞回；
            // 返回上一轮已写出的半截（result 非空=已跑过至少一条流），避免覆盖成空丢内容。
            if (dynamicContext.isFinalizeRequested() || dynamicContext.isCancelled()) {
                log.info("[Steer][flow] finalize/cancel 已请求，跳过重做流 step={}", stepId);
                return result != null ? result : (prevPartial != null ? prevPartial : "");
            }
            final String fp = prompt;
            result = callStepWithStreaming(specBuilder.apply(fp), dynamicContext, stepId, displayName, profile, fp, sessionId);
            if (!steerEnabled || !dynamicContext.hasSteerIdea() || dynamicContext.isFinalizeRequested()
                    || ++rounds >= steerMaxRounds) {
                break;
            }
            prevPartial = result;
            prevReasoning = cn.bugstack.ai.domain.agent.service.execute.common.ReasoningContentFilter.getLatestReasoning(sessionId);
        }
        return result;
    }

    /** 引导：把"用户新想法 + 上轮思考 + 上轮半截输出"折进本步 prompt（思考不关）。 */
    protected String buildSteerPrompt(String basePrompt, String idea, String prevPartial, String prevReasoning) {
        StringBuilder sb = new StringBuilder();
        sb.append("【用户在本步执行途中补充了新想法，请重做本步并把它纳入考虑，不要丢弃已有进展】\n");
        sb.append("用户补充：").append(idea).append("\n\n");
        if (prevReasoning != null && !prevReasoning.isBlank()) {
            String pr = prevReasoning.length() > 3000 ? prevReasoning.substring(0, 3000) + "...(截断)" : prevReasoning;
            sb.append("你刚才在本步的思考（被打断，可能半截）：\n").append(pr).append("\n\n");
        }
        if (prevPartial != null && !prevPartial.isBlank()) {
            String pp = prevPartial.length() > 2000 ? prevPartial.substring(0, 2000) + "...(截断)" : prevPartial;
            sb.append("你刚才在本步已写出的内容（被打断，可能半截）：\n").append(pp).append("\n\n");
        }
        sb.append("----- 本步原始任务 -----\n").append(basePrompt);
        return sb.toString();
    }

    /**
     * 引导串行传递：把用户引导折进 {@code currentTask}（原任务保留 + 追加引导）。flow 模式 Step2 规划
     * （{@code userRequest=getCurrentTask()}）与 Step4 执行都读 currentTask → 折入后引导完整串行传给下游所有步骤。
     * <p>只做"原始保留 + 追加"，不改写、不分类、不跨域重路由（属后续 C 阶段）。idea/currentTask 为空时安全降级，不触发引导时永不被调用 → 零影响。
     */
    protected void foldSteerIntoCurrentTask(DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext, String idea) {
        if (idea == null || idea.isBlank()) return;
        String prev = dynamicContext.getCurrentTask();
        String base = prev == null ? "" : prev.trim();
        String merged = base.isEmpty() ? idea.trim() : base + "\n\n【用户追加引导】" + idea.trim();
        dynamicContext.setCurrentTask(merged);
        log.info("[Steer][flow] 引导已折入 currentTask（len {} -> {}）", base.length(), merged.length());
    }

    /** 引导可观测：写一条 ai_event_log 标记行（stepName=steer_triggered）。 */
    protected void writeSteerMarker(String sessionId, String stepId, String idea, String augmentedPrompt) {
        if (eventLogServiceForSteer == null) return;
        try {
            eventLogServiceForSteer.log(cn.bugstack.ai.domain.agent.service.execute.EventLogEntry.builder()
                    .sessionId(sessionId)
                    .userId(MDC.get("userId")).tenantId(MDC.get("tenantId")).agentId(MDC.get("agentId"))
                    .billingScope(cn.bugstack.ai.domain.agent.service.execute.common.LlmObservationRecorder.BILLING_SCOPE_USER_CHARGEABLE)
                    .stepName("steer_triggered")
                    .inputPrompt("【引导触发】step=" + stepId + " | 用户补充=" + idea + "\n----- 重做本步的输入 -----\n" + augmentedPrompt)
                    .model("intervention").latencyMs(0L).build());
        } catch (Exception e) {
            log.debug("[Steer][flow] marker log failed: {}", e.getMessage());
        }
    }

    /** US-018：流式调用重试最大次数，默认与 Resilience4j llmCall retry.max-attempts 对齐 */
    @org.springframework.beans.factory.annotation.Value("${agent.streaming.retry-max-attempts:3}")
    protected int streamingRetryMaxAttempts;

    /** 引导回复：开关 + 单步最大重做轮次（防止反复引导死循环）。 */
    @org.springframework.beans.factory.annotation.Value("${agent.steer.enabled:true}")
    protected boolean steerEnabled;
    @org.springframework.beans.factory.annotation.Value("${agent.steer.max-rounds:3}")
    protected int steerMaxRounds;

    /** 引导可观测：写 steer_triggered 标记行。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    protected cn.bugstack.ai.domain.agent.service.execute.IEventLogService eventLogServiceForSteer;

    /** 流式调用无模型活动空闲超时（秒）：正文、reasoning_content、工具调用响应都会续期；每个 DAG 子步独立计时。 */
    @org.springframework.beans.factory.annotation.Value("${agent.streaming.idle-timeout-seconds:120}")
    protected int streamingIdleTimeoutSeconds;

    @org.springframework.beans.factory.annotation.Value("${agent.streaming.first-response-timeout-seconds:300}")
    protected int streamingFirstResponseTimeoutSeconds = 300;

    @org.springframework.beans.factory.annotation.Value("${agent.streaming.tool-timeout-seconds:300}")
    protected int streamingToolTimeoutSeconds = 300;

    @org.springframework.beans.factory.annotation.Value("${agent.streaming.tool-argument-timeout-seconds:300}")
    protected int streamingToolArgumentTimeoutSeconds = 300;

    /**
     * Token-Level Streaming：逐 token 发送 SSE event:token 事件，同时拼接完整响应返回。
     * <p>
     * US-018：添加手动重试循环，弥补 stream() 绕过 LlmCallGateway 导致的容错空白。
     * 仅在尚未输出且未执行工具时重试瞬时错误；失败保留原因并终止当前步骤。
     * <p>
     * Claude 改进：与非流式路径对齐——补 metrics + OutputModerationFilter + PiiMasker。
     */
    @SuppressWarnings("unchecked")
    protected String callChatClientWithTokenStreaming(
            ChatClient.ChatClientRequestSpec spec,
            DefaultFlowAgentExecuteStrategyFactory.DynamicContext dynamicContext,
            String stepName, String promptText) {
        long start = System.currentTimeMillis();
        StringBuilder fullResponse = new StringBuilder();
        final ChatResponse[] lastResponse = new ChatResponse[1];
        Exception lastFailure = null;
        // 2026-05-28：前端只展示"给用户看的回答"，检测到 === 执行结果 === 块后停止向前端推 token
        //（内部 fullResponse 仍累积完整文本，供 extractStepOutputData 抠"输出数据"传下游）。
        final String RESULT_BLOCK_MARKER = "=== 执行结果 ===";
        final int[] displaySentLen = {0};      // 已推送给前端的 fullResponse 字符数
        final boolean[] resultBlockCut = {false};

        // v1.3.2 (2026-05-14)：按 sessionId 隔离 ReasoningContentFilter 缓存。
        // flow step4 DAG 并行子步骤共享同一 filter Bean，过去用全局 AtomicReference 互相覆盖 → mimo 400。
        // 优先从 dynamicContext 拿 sessionId（execute 入口塞入），dag-step 线程读 MDC 拿不到。
        String __sidFromCtx = dynamicContext.getValue("sessionId");
        String __sid = (__sidFromCtx != null && !__sidFromCtx.isBlank()) ? __sidFromCtx : MDC.get("sessionId");
        // 2026-06-23 修跨题串扰：reasoning_content 注入缓存按 runId 隔离（execute 入口保证非空），避免同 session 多题串。
        String __runId = dynamicContext.getValue("runId");
        // G1-C：写回 MDC，让 Reactor 自动上下文传播在 blockLast 订阅时捕获、恢复到 boundedElastic 工具线程，
        // MeteredToolCallback 才能拿到 sessionId 触发审批。线程池 wrap 的 finally 会统一还原 MDC。
        if (__sid != null && !__sid.isBlank()) MDC.put("sessionId", __sid);
        // 立即回答/引导 mid-stream 截断触发器：answer_now/steer emit 它 → takeUntilOther 优雅完成 Flux → 拿到半截。
        // 不触发时对原流完全透明（companion 永不 emit）；Sinks.one 的 replay 语义可处理"刚 emit 就被订阅"的竞态。
        reactor.core.publisher.Sinks.One<Object> __cancelTrigger = reactor.core.publisher.Sinks.one();
        dynamicContext.registerCancelTrigger(__cancelTrigger);
        // 立即回答 finalize（stepName 含 answer_now）那一发关思考：与 scopeSession 同机制（订阅在调用线程，filter 读 ThreadLocal）。
        // 其余步骤 __noThink=false，scopeNoThinking 退化为 no-op → 零影响。
        boolean __noThink = stepName != null && stepName.contains("answer_now");
        try (AutoCloseable __scope = cn.bugstack.ai.domain.agent.service.execute.common.ReasoningContentFilter.scopeCall(__sid, __runId);
             AutoCloseable __noThinkScope = __noThink
                     ? cn.bugstack.ai.domain.agent.service.execute.common.ReasoningContentFilter.scopeNoThinking(__sid)
                     : (AutoCloseable) () -> {}) {
        for (int attempt = 1; attempt <= streamingRetryMaxAttempts; attempt++) {
            // 每次重试前检查取消：避免 cancel 后仍等 30s × N 次超时
            if (dynamicContext.isCancelled() || Thread.currentThread().isInterrupted()) {
                log.info("[Cancel] streaming retry loop aborted before attempt {}/{} due to cancellation, step={}",
                        attempt, streamingRetryMaxAttempts, stepName);
                throw new CancellationException("execution cancelled before retry");
            }
            fullResponse.setLength(0);
            lastResponse[0] = null;
            displaySentLen[0] = 0;
            resultBlockCut[0] = false;
            cn.bugstack.ai.domain.agent.service.execute.common.StreamingActivityTracker.Activity __activity =
                    cn.bugstack.ai.domain.agent.service.execute.common.StreamingActivityTracker.start(
                            stepName + "#attempt-" + attempt);
            cn.bugstack.ai.domain.agent.service.execute.common.StreamingProgressEmitter.attach(
                    __activity, dynamicContext.getValue("emitter"), stepName, __sid, __runId);
            try {
                spec = spec.toolContext(java.util.Map.of(
                        cn.bugstack.ai.domain.agent.service.execute.common.StreamingActivityTracker.CONTEXT_KEY, __activity));
                try (AutoCloseable __activityScope =
                             cn.bugstack.ai.domain.agent.service.execute.common.StreamingActivityTracker.scope(__activity)) {
                Flux<ChatClientResponse> flux = spec.stream().chatClientResponse()
                        .doOnNext(__activity::markDecodedResponse);
                cn.bugstack.ai.domain.agent.service.execute.common.StreamingActivityTracker
                        .timeoutOnInactivity(flux, __activity, Duration.ofSeconds(streamingIdleTimeoutSeconds),
                                Duration.ofSeconds(streamingFirstResponseTimeoutSeconds), Duration.ofSeconds(streamingToolTimeoutSeconds),
                                Duration.ofSeconds(streamingToolArgumentTimeoutSeconds))
                .map(cr -> {
                    if (cr.chatResponse() != null) lastResponse[0] = cr.chatResponse();
                    // 2026-05-07 修：getText() 在 tool_use / metadata-only 末帧会返回 null，
                    // FluxMap 不允许 mapper 返回 null，必须兜成 ""
                    String raw = cr.chatResponse() != null
                            && cr.chatResponse().getResult() != null
                            && cr.chatResponse().getResult().getOutput() != null
                            ? cr.chatResponse().getResult().getOutput().getText()
                            : null;
                    String text = raw == null ? "" : raw;
                    fullResponse.append(text);
                    return text;
                }).doOnNext(token -> {
                    // 已进入"执行结果"块 → 不再向前端推（内部 fullResponse 仍在累积）
                    if (resultBlockCut[0]) return;
                    String full = fullResponse.toString();
                    int mi = full.indexOf(RESULT_BLOCK_MARKER);
                    if (mi >= 0) {
                        // 命中块：把 marker 前内容推完（紧邻的 ``` 代码围栏也一起藏掉），之后截断
                        int cut = mi;
                        String before = full.substring(0, mi);
                        int fence = before.lastIndexOf("```");
                        if (fence >= 0 && before.substring(fence).trim().equals("```")) {
                            cut = fence;
                        }
                        if (cut > displaySentLen[0]) {
                            sendTokenEvent(dynamicContext, full.substring(displaySentLen[0], cut), stepName, MDC.get("requestId"));
                        }
                        displaySentLen[0] = full.length();
                        resultBlockCut[0] = true;
                    } else {
                        // 未命中：推"安全段"，末尾保留 (markerLen-1) 字符，防止把正在形成的 marker 提前漏给前端
                        int safeEnd = full.length() - (RESULT_BLOCK_MARKER.length() - 1);
                        if (safeEnd > displaySentLen[0]) {
                            sendTokenEvent(dynamicContext, full.substring(displaySentLen[0], safeEnd), stepName, MDC.get("requestId"));
                            displaySentLen[0] = safeEnd;
                        }
                    }
                }).doOnComplete(() -> {
                    // 没出现块 → 把保留的尾巴补推；出现块 → 尾巴是块内容，不推给前端
                    if (!resultBlockCut[0]) {
                        String full = fullResponse.toString();
                        if (full.length() > displaySentLen[0]) {
                            sendTokenEvent(dynamicContext, full.substring(displaySentLen[0]), stepName, MDC.get("requestId"));
                        }
                    } else {
                        // 模型偶尔会违反“先给用户正文、再给结构化块”的约定，直接从 marker 开始输出。
                        // 此时原逻辑会把整段都作为下游业务产物隐藏，前端最终只剩一张空步骤卡。
                        // 仅在 marker 前确实没有可见正文时，完整展示结构化产物作为兜底；正常双段输出不受影响。
                        String fallback = buildResultBlockDisplayFallback(fullResponse.toString());
                        if (!fallback.isBlank()) {
                            sendTokenEvent(dynamicContext, fallback, stepName, MDC.get("requestId"));
                        }
                    }
                    sendTokenEvent(dynamicContext, "[DONE]", stepName, MDC.get("requestId"));
                }).doOnError(e -> {
                    Throwable t = e;
                    while (t != null) {
                        if (t instanceof org.springframework.web.reactive.function.client.WebClientResponseException wcre) {
                            String body = wcre.getResponseBodyAsString();
                            if (body.length() > 2000) body = body.substring(0, 2000) + "...(truncated)";
                            log.error("[Streaming] step={} HTTP {} gateway error body: {}", stepName, wcre.getStatusCode(), body);
                            break;
                        }
                        t = t.getCause();
                    }
                })
                // 立即回答/引导：trigger 一 emit → 优雅完成 Flux（取消上游 WebClient，LLM 真停）→ blockLast 返回半截
                .takeUntilOther(__cancelTrigger.asMono())
                .blockLast();
                }

                // mid-stream 截断时上游被取消、doOnComplete 不触发，补发 [DONE] 收尾该 step 的 token 流
                if (dynamicContext.isFinalizeRequested() || dynamicContext.hasSteerIdea()) {
                    sendTokenEvent(dynamicContext, "[DONE]", stepName, MDC.get("requestId"));
                }

                // 流式调用返回后检查取消：如果在 blockLast() 期间被取消，丢弃过期结果
                if (dynamicContext.isCancelled() || Thread.currentThread().isInterrupted()) {
                    log.info("[Cancel] streaming returned after cancellation, discarding stale result, step={}", stepName);
                    throw new CancellationException("execution cancelled during streaming");
                }

                long latency = System.currentTimeMillis() - start;
                String result = fullResponse.toString();

                long promptTokens = 0L, completionTokens = 0L;
                // v1.3.1：从 "streaming" 字面量改成 "unknown"，与 recorder 内部 fallback 对齐
                String model = "unknown";
                if (lastResponse[0] != null && lastResponse[0].getMetadata() != null) {
                    if (lastResponse[0].getMetadata().getUsage() != null) {
                        Usage u = lastResponse[0].getMetadata().getUsage();
                        promptTokens = u.getPromptTokens() != null ? u.getPromptTokens() : 0L;
                        completionTokens = u.getCompletionTokens() != null ? u.getCompletionTokens() : 0L;
                    }
                    String m = lastResponse[0].getMetadata().getModel();
                    if (m != null && !m.isBlank()) model = m;
                }

                log.info("[Streaming] step={} model={} promptTokens={} completionTokens={} latency={}ms",
                        stepName, model, promptTokens, completionTokens, latency);
                // 立即回答可观测：把本步（含被截断步）的 token 累加进本轮上下文，供 finalize marker 报告叠加值
                dynamicContext.addTokens(promptTokens, completionTokens);


                if (result.isBlank() && !dynamicContext.isFinalizeRequested() && !dynamicContext.hasSteerIdea()) {
                    throw cn.bugstack.ai.domain.agent.service.execute.common.ModelStreamException.emptyAnswer();
                }
                llmObservationRecorder.record(buildCallContext(stepName, promptText, result, model, dynamicContext),
                        lastResponse[0], latency, null);
                result = OutputModerationFilter.check(result);
                return result;
            } catch (Exception e) {
                __activity.cancel();
                CancellationException cancellation = StreamingRetryPolicy.cancellation(e);
                if (cancellation != null) throw cancellation;
                lastFailure = e;
                if (!StreamingRetryPolicy.canRetry(e, __activity.hasToolActivity(), fullResponse.length(),
                        attempt, streamingRetryMaxAttempts)) {
                    log.warn("[Streaming] step={} failed; full request will not be replayed, toolStarted={} chars={} error={}",
                            stepName, __activity.hasToolActivity(), fullResponse.length(), e.toString());
                    break;
                }
                log.warn("[Streaming] step={} attempt {}/{} failed before output or tools; retrying: {}",
                        stepName, attempt, streamingRetryMaxAttempts, e.toString());
                sleepBeforeStreamingRetry(stepName, attempt);
            } finally {
                __activity.cancel();
            }
        }

        // 保底：异常/超时路径也要收尾，让前端卡片结束，DAG future 返回后依赖步骤才能继续进入错误兜底。
        sendTokenEvent(dynamicContext, "[DONE]", stepName, MDC.get("requestId"));

        // A partial answer is not a completed step. Preserve the original cause for
        // the step card and observation record, and stop dependent DAG steps.
        llmObservationRecorder.record(buildCallContext(stepName, promptText, fullResponse.toString(), "unknown", dynamicContext),
                lastResponse[0], System.currentTimeMillis() - start, lastFailure);
        throw StreamingRetryPolicy.failed(stepName, lastFailure);
        } catch (Exception scopeEx) {
            if (scopeEx instanceof RuntimeException runtime) throw runtime;
            throw StreamingRetryPolicy.failed(stepName, scopeEx);
        } finally {
            dynamicContext.unregisterCancelTrigger(__cancelTrigger);
        }
    }

    /**
     * 当模型只返回 {@code === 执行结果 ===} 结构化块时，构造可供步骤卡展示的兜底正文。
     * 正常情况下 marker 前已经有用户可见回答，此方法返回空串，避免重复展示业务产物。
     */
    static String buildResultBlockDisplayFallback(String fullResponse) {
        if (fullResponse == null || fullResponse.isBlank()) return "";
        final String marker = "=== 执行结果 ===";
        int markerIndex = fullResponse.indexOf(marker);
        if (markerIndex < 0) return "";

        String visiblePrefix = fullResponse.substring(0, markerIndex).trim();
        // marker 常被包在 Markdown fence 中；单独的 fence 不算用户可见正文。
        visiblePrefix = visiblePrefix.replaceFirst("(?s)```[^\\r\\n]*$", "").trim();
        if (!visiblePrefix.isBlank()) return "";

        String resultBlock = fullResponse.substring(markerIndex + marker.length()).trim();
        resultBlock = resultBlock.replaceFirst("(?s)^```[^\\r\\n]*[\\r\\n]*", "");
        resultBlock = resultBlock.replaceFirst("(?s)[\\r\\n]*```\\s*$", "").trim();
        if (resultBlock.isBlank()) return "";

        return "> 本步骤未单独生成展示正文，以下为实际执行产物。\n\n" + resultBlock;
    }

    /**
     * 判断异常是否由 Flux idle timeout 触发（cause chain 中含 TimeoutException）。
     */
    private void sleepBeforeStreamingRetry(String stepName, int failedAttempt) {
        long baseDelayMs = 2_000L << Math.max(0, failedAttempt - 1);
        long jitterMs = ThreadLocalRandom.current().nextLong(-500L, 501L);
        long delayMs = Math.max(0L, baseDelayMs + jitterMs);
        log.info("[Streaming] step={} retry backoff after attempt {}: {}ms", stepName, failedAttempt, delayMs);
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("streaming retry backoff interrupted");
        }
    }

    private boolean isStreamingTimeout(Exception e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof TimeoutException) return true;
            t = t.getCause();
        }
        return false;
    }


}
