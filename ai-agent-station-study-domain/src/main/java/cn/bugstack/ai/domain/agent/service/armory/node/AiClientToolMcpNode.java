package cn.bugstack.ai.domain.agent.service.armory.node;

import cn.bugstack.ai.domain.agent.model.entity.ArmoryCommandEntity;
import cn.bugstack.ai.domain.agent.model.valobj.enums.AiAgentEnumVO;
import cn.bugstack.ai.domain.agent.model.valobj.AiClientToolMcpVO;
import cn.bugstack.ai.domain.agent.service.armory.node.factory.DefaultArmoryStrategyFactory;
import cn.bugstack.ai.domain.agent.service.execute.common.McpClientRegistry;
import cn.bugstack.wrench.design.framework.tree.StrategyHandler;
import com.alibaba.fastjson.JSON;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP客户端配置节点
 *
 * @author xiaofuge bugstack.cn @小傅哥
 * 2025/7/5 12:48
 */
@Slf4j
@Service
public class AiClientToolMcpNode extends AbstractArmorySupport {

    @Resource
    private AiClientModelNode aiClientModelNode;

    @Resource
    private McpClientRegistry mcpClientRegistry;

    @org.springframework.beans.factory.annotation.Autowired
    private cn.bugstack.ai.domain.agent.service.security.WorkspaceMcpPolicy workspaceMcpPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private cn.bugstack.ai.domain.agent.service.execute.event.RunPreparationProgress preparationProgress;

    @Override
    protected String doApply(ArmoryCommandEntity requestParameter, DefaultArmoryStrategyFactory.DynamicContext dynamicContext) throws Exception {
        log.info("Ai Agent 构建节点，Tool MCP 工具配置{}", JSON.toJSONString(requestParameter));

        List<AiClientToolMcpVO> aiClientToolMcpList = dynamicContext.getValue(dataName());

        if (aiClientToolMcpList == null || aiClientToolMcpList.isEmpty()) {
            log.warn("没有需要被初始化的 ai client tool mcp");
            return router(requestParameter, dynamicContext);
        }

        for (AiClientToolMcpVO mcpVO : aiClientToolMcpList) {
            var budget = cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry.find(Map.of());
            if (budget != null) budget.checkActive();
            List<cn.bugstack.ai.domain.agent.model.valobj.AiClientModelVO> models =
                    dynamicContext.getValue(AiAgentEnumVO.AI_CLIENT_MODEL.getDataName());
            if (!requiresEagerConnection(mcpVO.getMcpId(),models)) continue;
            try {
                // 治本：装配复用。该 mcpId 已被其它 agent 装配过且连接仍在册 → 直接复用，
                // 不再 createMcpSyncClient + registerBean。删旧建新会 close 旧连接，孤儿化
                // 已装配 agent 缓存的 ToolCallback（下次调用瞬间抛 "Failed to enqueue message"）。
                // 连接若已死，由业务路径(getFreshCallback/forceReconnect)负责重建，不在装配期处理。
                if (mcpClientRegistry.hasClient(mcpVO.getMcpId())) {
                    log.info("[McpReuse] mcpId={} name={} 复用已注册连接，跳过重建", mcpVO.getMcpId(), mcpVO.getMcpName());
                    continue;
                }

                // 创建 MCP 服务
                mcpClientRegistry.ensureClient(mcpVO,this::createMcpSyncClient);
            } catch (Exception ex) {
                // 单个 MCP 不可达不应阻塞整个 agent 装配（否则一个坏 URL 让所有 agent 全废）
                log.warn("[McpInit] MCP id={} name={} 初始化失败，已跳过：{}",
                        mcpVO.getMcpId(), mcpVO.getMcpName(), ex.toString());
            }
        }

        return router(requestParameter, dynamicContext);
    }

    /** Keep dependency edges for authorization/invalidation, but connect lazy bindings only on request_tool. */
    public static boolean requiresEagerConnection(String mcpId,List<cn.bugstack.ai.domain.agent.model.valobj.AiClientModelVO> models) {
        if (models==null || models.isEmpty()) return true;
        boolean referenced=false;
        for (var model:models) {
            if (model.getToolMcpIds()==null || !model.getToolMcpIds().contains(mcpId)) continue;
            referenced=true;
            var policy=cn.bugstack.ai.domain.agent.model.valobj.WorkspaceNodePolicy.fromCapabilities(model.getCapabilitiesJson());
            if (policy==null || policy.eager(mcpId)) return true;
        }
        return !referenced;
    }

    @Override
    public StrategyHandler<ArmoryCommandEntity, DefaultArmoryStrategyFactory.DynamicContext, String> get(ArmoryCommandEntity requestParameter, DefaultArmoryStrategyFactory.DynamicContext dynamicContext) throws Exception {
        return aiClientModelNode;
    }

    @Override
    protected String beanName(String beanId) {
        return AiAgentEnumVO.AI_CLIENT_TOOL_MCP.getBeanName(beanId);
    }

    @Override
    protected String dataName() {
        return AiAgentEnumVO.AI_CLIENT_TOOL_MCP.getDataName();
    }

    public void registerMcpBean(String mcpId, McpSyncClient mcpSyncClient) {
        registerBean(beanName(mcpId), McpSyncClient.class, mcpSyncClient);
    }

    private Object initializeOrClose(McpSyncClient client) {
        try { return client.initialize(); }
        catch(RuntimeException failure) { try { client.close(); } catch(RuntimeException ignored) {} throw failure; }
    }
    public McpSyncClient createMcpSyncClient(AiClientToolMcpVO aiClientToolMcpVO) {
        workspaceMcpPolicy.validate(aiClientToolMcpVO);
        try (var ignored = preparationProgress == null ? null : preparationProgress.connecting(aiClientToolMcpVO.getMcpName())) {
            return createValidatedMcpSyncClient(aiClientToolMcpVO);
        }
    }

    private McpSyncClient createValidatedMcpSyncClient(AiClientToolMcpVO aiClientToolMcpVO) {
        String transportType = aiClientToolMcpVO.getTransportType();

        switch (transportType) {
            case "sse" -> {
                AiClientToolMcpVO.TransportConfigSse transportConfigSse = aiClientToolMcpVO.getTransportConfigSse();
                // http://127.0.0.1:9999/sse?apikey=DElk89iu8Ehhnbu
                String originalBaseUri = transportConfigSse.getBaseUri();
                String baseUri;
                String sseEndpoint;

                java.net.URI originalUri = java.net.URI.create(originalBaseUri);
                if (originalUri.getRawPath() != null && !originalUri.getRawPath().isBlank()
                        && !"/".equals(originalUri.getRawPath())) {
                    baseUri = originalUri.getScheme() + "://" + originalUri.getRawAuthority();
                    sseEndpoint = originalUri.getRawPath();
                    if (originalUri.getRawQuery() != null) sseEndpoint += "?" + originalUri.getRawQuery();
                } else {
                    baseUri = originalBaseUri;
                    sseEndpoint = transportConfigSse.getSseEndpoint();
                }

                sseEndpoint = StringUtils.isBlank(sseEndpoint) ? "/sse" : sseEndpoint;

                java.net.http.HttpRequest.Builder headers = java.net.http.HttpRequest.newBuilder();
                if (transportConfigSse.getHeaders() != null) transportConfigSse.getHeaders().forEach(headers::header);
                var sseBuilder = HttpClientSseClientTransport
                        .builder(baseUri) // 使用截取后的 baseUri
                        .sseEndpoint(sseEndpoint) // 使用截取或默认的 sseEndpoint
                        .requestBuilder(headers)
                        .clientBuilder(java.net.http.HttpClient.newBuilder()
                                .followRedirects(java.net.http.HttpClient.Redirect.NEVER));
                if (transportConfigSse.isWorkspaceOwned()) {
                    sseBuilder.messageEndpointValidator((base, endpointValue) -> {
                        java.net.URI endpointUri = base.resolve(endpointValue);
                        if (!java.util.Objects.equals(base.getScheme(), endpointUri.getScheme())
                                || !java.util.Objects.equals(base.getHost(), endpointUri.getHost())
                                || base.getPort() != endpointUri.getPort()
                                || endpointUri.getUserInfo() != null || endpointUri.getFragment() != null) {
                            throw new io.modelcontextprotocol.client.transport.InvalidSseMessageEndpointException(
                                    "SSE message endpoint must stay on its approved origin", endpointValue);
                        }
                    });
                }
                HttpClientSseClientTransport sseClientTransport = sseBuilder.build();

                McpSyncClient mcpSyncClient = McpClient.sync(sseClientTransport).requestTimeout(Duration.ofSeconds(aiClientToolMcpVO.getRequestTimeout())).build();
                var init_sse = initializeOrClose(mcpSyncClient);

                log.info("Tool SSE MCP Initialized {}", init_sse);
                return mcpSyncClient;
            }
            case "stdio" -> {
                AiClientToolMcpVO.TransportConfigStdio transportConfigStdio = aiClientToolMcpVO.getTransportConfigStdio();
                Map<String, AiClientToolMcpVO.TransportConfigStdio.Stdio> stdioMap = transportConfigStdio.getStdio();
                AiClientToolMcpVO.TransportConfigStdio.Stdio stdio = stdioMap.get(aiClientToolMcpVO.getMcpName());

                // https://github.com/modelcontextprotocol/servers/tree/main/src/filesystem
                Map<String, String> envMap = resolveInlineJsonEnv(stdio.getEnv());
                List<String> resolvedArgs = resolveRelativePaths(stdio.getArgs());

                var stdioParams = ServerParameters.builder(stdio.getCommand())
                        .args(resolvedArgs)
                        .env(envMap)
                        .build();

                var mcpClient = McpClient.sync(new StdioClientTransport(stdioParams, new io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapperSupplier().get()))
                        .requestTimeout(Duration.ofSeconds(aiClientToolMcpVO.getRequestTimeout())).build();
                var init_stdio = initializeOrClose(mcpClient);

                log.info("Tool Stdio MCP Initialized {}", init_stdio);
                return mcpClient;
            }
            case "streamable-http", "streamablehttp" -> {
                AiClientToolMcpVO.TransportConfigStreamableHttp cfg = aiClientToolMcpVO.getTransportConfigStreamableHttp();
                // 完整 URL 拆成 baseUrl(scheme://host) + endpoint(path[?query])：WebClient.baseUrl 只接 host，路径走 endpoint()
                URI uri = URI.create(cfg.getUrl());
                String baseUrl = uri.getScheme() + "://" + uri.getAuthority();
                String endpoint = (uri.getRawPath() == null || uri.getRawPath().isBlank()) ? "/mcp" : uri.getRawPath();
                if (uri.getRawQuery() != null && !uri.getRawQuery().isBlank()) {
                    endpoint = endpoint + "?" + uri.getRawQuery();
                }

                // header 认证走 WebClient.defaultHeader（streamable-http 不在 URL 带 key，避开 query 参数被 strip 的已知问题）
                WebClient.Builder webClientBuilder = WebClient.builder().baseUrl(baseUrl)
                        .filter(AiClientToolMcpNode::filterStreamableRequest);
                if (cfg.getHeaders() != null) {
                    cfg.getHeaders().forEach(webClientBuilder::defaultHeader);
                }

                var streamableTransport = io.modelcontextprotocol.client.transport.WebClientStreamableHttpTransport
                        .builder(webClientBuilder)
                        .endpoint(endpoint)
                        .build();

                McpSyncClient mcpSyncClient = McpClient.sync(streamableTransport)
                        .requestTimeout(Duration.ofSeconds(aiClientToolMcpVO.getRequestTimeout())).build();
                var init_streamable = initializeOrClose(mcpSyncClient);

                log.info("Tool Streamable-HTTP MCP Initialized {}", init_streamable);
                return mcpSyncClient;
            }
        }

        throw new RuntimeException("err! transportType " + transportType + " not exist!");
    }

    static Mono<ClientResponse> filterStreamableRequest(ClientRequest request, ExchangeFunction next) {
        URI uri = request.url();
        // Qianfan search can open a sessionless SSE listener, but rejects replies to its own pings.
        // Its discovery and search requests use POST and still go through the SDK's transport.
        if (request.method() == HttpMethod.GET && !request.headers().containsKey("Mcp-Session-Id")
                && "https".equalsIgnoreCase(uri.getScheme()) && "qianfan.baidubce.com".equalsIgnoreCase(uri.getHost())
                && ("/v2/tools/web-search/mcp".equals(uri.getPath()) || "/v2/tools/web-search/mcp/".equals(uri.getPath()))) {
            return Mono.just(ClientResponse.create(HttpStatus.METHOD_NOT_ALLOWED).build());
        }
        return next.exchange(request);
    }

    /**
     * MCP 子进程 args 中可能包含相对文件路径（如 mcp-stdio-wrapper.js）。
     * 当 CWD 不是项目根目录时（如 IDE 从子模块启动），这些路径会找不到。
     * 此方法检测相对路径，如果 CWD 下不存在但项目根下存在，则替换为绝对路径。
     */
    private List<String> resolveRelativePaths(List<String> args) {
        if (args == null || args.isEmpty()) return args;

        String projectRoot = findProjectRoot();
        if (projectRoot == null) return args;

        List<String> resolved = new ArrayList<>(args.size());
        for (String arg : args) {
            if (!arg.startsWith("-") && (arg.contains("/") || arg.contains("\\"))) {
                File asIs = new File(arg);
                if (!asIs.isAbsolute() && !asIs.exists()) {
                    File fromRoot = new File(projectRoot, arg);
                    if (fromRoot.exists()) {
                        String absPath = fromRoot.getAbsolutePath();
                        log.info("[McpPath] 相对路径修正: {} -> {}", arg, absPath);
                        resolved.add(absPath);
                        continue;
                    }
                }
            }
            resolved.add(arg);
        }
        return resolved;
    }

    /** 向上遍历查找包含 .git 目录的项目根 */
    private String findProjectRoot() {
        File dir = new File(System.getProperty("user.dir")).getAbsoluteFile();
        while (dir != null) {
            if (new File(dir, ".git").exists()) {
                return dir.getAbsolutePath();
            }
            dir = dir.getParentFile();
        }
        return null;
    }

    /**
     * 处理 env 中内嵌 JSON 的场景。
     * 如果某个 env 值以 '{' 开头且以 '}' 结尾，说明是内嵌 JSON 内容（如 Google OAuth 凭证），
     * 自动写入临时文件并将 env 值替换为文件路径，这样 MCP 子进程就能正确读取。
     */
    private Map<String, String> resolveInlineJsonEnv(Map<String, String> env) {
        if (env == null || env.isEmpty()) {
            return env;
        }
        Map<String, String> resolved = new HashMap<>(env);
        for (Map.Entry<String, String> entry : resolved.entrySet()) {
            String value = entry.getValue();
            if (value != null && value.startsWith("{") && value.endsWith("}")) {
                try {
                    File tempFile = File.createTempFile("mcp-env-", ".json");
                    tempFile.deleteOnExit();
                    Files.write(tempFile.toPath(), value.getBytes(StandardCharsets.UTF_8));
                    entry.setValue(tempFile.getAbsolutePath());
                    log.info("[McpEnv] 内嵌 JSON 已写入临时文件: key={} file={}", entry.getKey(), tempFile.getAbsolutePath());
                } catch (Exception e) {
                    log.warn("[McpEnv] 写入临时文件失败: key={}", entry.getKey(), e);
                }
            }
        }
        return resolved;
    }

}
