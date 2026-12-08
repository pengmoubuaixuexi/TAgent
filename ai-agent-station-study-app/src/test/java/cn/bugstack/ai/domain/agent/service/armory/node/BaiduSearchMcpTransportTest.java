package cn.bugstack.ai.domain.agent.service.armory.node;

import cn.bugstack.ai.domain.agent.model.valobj.AiClientToolMcpVO;
import cn.bugstack.ai.domain.agent.service.execute.common.McpClientRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.WebClientStreamableHttpTransport;
import org.junit.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.*;

public class BaiduSearchMcpTransportTest {
    private static final URI SEARCH = URI.create("https://qianfan.baidubce.com/v2/tools/web-search/mcp");

    @Test public void suppressesOnlyTheSessionlessListenerForQianfanSearch() {
        var next = mock(ExchangeFunction.class);
        var listener = ClientRequest.create(HttpMethod.GET, SEARCH).build();

        var response = AiClientToolMcpNode.filterStreamableRequest(listener, next).block();

        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, response.statusCode());
        verifyNoInteractions(next);
    }

    @Test public void forwardsSearchPostsAndOtherListenersIntact() {
        var next = mock(ExchangeFunction.class);
        when(next.exchange(any())).thenReturn(Mono.just(ClientResponse.create(HttpStatus.OK).build()));
        var search = ClientRequest.create(HttpMethod.POST, SEARCH).header("Authorization", "Bearer test").build();
        var sessionListener = ClientRequest.create(HttpMethod.GET, SEARCH).header("Mcp-Session-Id", "test-session").build();
        var otherBaiduTool = ClientRequest.create(HttpMethod.GET, SEARCH.resolve("/v2/tools/other/mcp")).build();
        var otherHost = ClientRequest.create(HttpMethod.GET, URI.create("https://example.invalid/v2/tools/web-search/mcp")).build();

        for (var request : new ClientRequest[]{search, sessionListener, otherBaiduTool, otherHost}) {
            assertEquals(HttpStatus.OK, AiClientToolMcpNode.filterStreamableRequest(request, next).block().statusCode());
            verify(next).exchange(same(request));
        }
    }

    @Test public void registryHealthReflectsRealListToolsSuccessAndFailure() {
        for (boolean available : new boolean[]{true, false}) {
            List<String> methods = new CopyOnWriteArrayList<>();
            var json = new ObjectMapper();
            var builder = WebClient.builder().baseUrl("https://" + SEARCH.getHost())
                    .filter(AiClientToolMcpNode::filterStreamableRequest)
                    .exchangeFunction(request -> {
                        assertEquals(HttpMethod.POST, request.method());
                        var wire = new MockClientHttpRequest(request.method(), request.url());
                        return request.writeTo(wire, ExchangeStrategies.withDefaults()).then(Mono.defer(wire::getBodyAsString))
                                .flatMap(body -> Mono.fromCallable(() -> {
                                    var message = json.readTree(body);
                                    String method = message.path("method").asText();
                                    methods.add(method);
                                    if ("notifications/initialized".equals(method)) {
                                        return ClientResponse.create(HttpStatus.ACCEPTED).build();
                                    }
                                    if ("tools/list".equals(method) && !available) {
                                        return ClientResponse.create(HttpStatus.SERVICE_UNAVAILABLE).build();
                                    }
                                    var response = json.createObjectNode().put("jsonrpc", "2.0");
                                    response.set("id", message.get("id"));
                                    var result = response.putObject("result");
                                    switch (method) {
                                        case "initialize" -> {
                                            result.put("protocolVersion", "2025-06-18");
                                            result.putObject("serverInfo").put("name", "fixture").put("version", "1");
                                            result.putObject("capabilities").putObject("tools");
                                        }
                                        case "tools/list" -> result.putArray("tools");
                                        default -> throw new AssertionError("Unexpected MCP request: " + method);
                                    }
                                    return ClientResponse.create(HttpStatus.OK)
                                            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                                            .body(response.toString()).build();
                                }));
                    });
            var transport = WebClientStreamableHttpTransport.builder(builder).endpoint(SEARCH.getPath()).build();
            var client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(2)).build();
            var registry = new McpClientRegistry();
            String connectionId = "baidu-search-fixture";
            try {
                var config = AiClientToolMcpVO.builder().mcpId(connectionId).mcpName("Baidu Search fixture").build();
                registry.register(connectionId, config, client, ignored -> client);
                client.initialize();
                var health = registry.snapshotSelected(Set.of(connectionId)).get(0);

                assertEquals(available ? "alive" : "dead", health.status());
                assertTrue(health.lastProbeAt() != null);
                assertEquals(available, health.lastProbeOkAt() != null);
                assertNull(health.lastSuccessAt());
                assertEquals(List.of("initialize", "notifications/initialized", "tools/list"), methods);
            } finally {
                registry.shutdown();
            }
        }
    }
}
