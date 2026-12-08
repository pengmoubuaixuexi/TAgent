package cn.bugstack.ai.trigger.project;

import cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry;
import cn.bugstack.ai.domain.agent.service.model.ModelProviderAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.ApplicationContext;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ProjectRevisionWriterTest {
    private final ObjectMapper json = new ObjectMapper();
    private final List<JsonNode> requests = new ArrayList<>();
    private final List<String> runIds = new ArrayList<>();

    @Test public void longTableCanDeleteRowsWithOneSmallResponseAndKeepOtherRowsExactly() {
        List<String> lines = new ArrayList<>(List.of("|账户|值|", "|---|---|"));
        IntStream.range(0, 100).forEach(i -> lines.add("|row-" + i + "|" + "sample".repeat(10) + "|  "));
        String source = String.join("\r\n", lines);
        var writer = writer(response("""
                {"edits":[{"first":75,"last":76,"text":""},{"first":102,"last":102,"text":""}]}
                """));
        lines.subList(74, 76).clear();
        lines.remove(lines.size() - 1);
        assertEquals(String.join("\r\n", lines), writer.draft("alice", source, "删除指定行", null, null));
        assertEquals(1, requests.size());
        assertEquals(102, requests.get(0).path("units").size());
    }

    @Test public void proseCanUseExactSubstringAndRejectAmbiguousAnchors() {
        String source = "There are 50 samples. The rest is unchanged.";
        var writer = writer(response("""
                {"edits":[{"first":1,"last":1,"old":"50","text":"60"}]}
                """), response("""
                {"edits":[{"first":1,"last":1,"old":"50","text":"60"}]}
                """));
        assertEquals("There are 60 samples. The rest is unchanged.", writer.draft("alice", source, "更正数量", null, null));
        var bad = assertThrows(ResponseStatusException.class,
                () -> writer.draft("alice", "There are 50 here and 50 there.", "更正一个数量", null, null));
        assertEquals(502, bad.getStatusCode().value());
        assertTrue(bad.getReason().contains("无法与原文核对"));
    }

    @Test public void truncationPlansByIntendedOutputAndRefinesOnlyTheFailingPiece() {
        String opening = "开头".repeat(1400), detail = "过程".repeat(1400), closing = "结尾".repeat(1400);
        ChatResponse truncated = reply("{\"text\":\"discard\",\"join\":\"none\"}", "length");
        var writer = writer(truncated,
                response("""
                        {"guide":"连贯的中文叙述","parts":["开头","过程和结尾"]}
                        """),
                piece(opening, "none"), truncated,
                response("{\"parts\":[\"过程\",\"结尾\"]}"), piece(detail, "none"), piece(closing, "none"));
        assertEquals(opening + detail + closing, writer.draft("alice", "一句话。", "把本段充分展开", "旧依据", "新依据"));
        assertEquals(7, requests.size());
        assertEquals("过程和结尾", requests.get(5).path("parentTask").asText());
        assertEquals(opening.substring(opening.length() - 320), requests.get(5).path("previousEnding").asText());
        assertEquals("新依据", requests.get(6).path("currentSourceExcerpt").asText());
        assertEquals(1, runIds.stream().distinct().count());
        assertNull(RunBudgetRegistry.find(Map.of()));
    }

    @Test public void combinedDraftStillRespectsTheParagraphCharacterLimit() {
        var writer = writer(response("{\"guide\":\"same style\",\"parts\":[\"opening\",\"closing\"]}"),
                piece("x".repeat(7000), "none"), piece("y".repeat(6000), "space"));
        var tooLong = assertThrows(ResponseStatusException.class,
                () -> writer.draft("alice", "一段简报。", "增加细节", null, null));
        assertEquals(400, tooLong.getStatusCode().value());
        assertTrue(tooLong.getReason().contains("修订后的段落超过 12000 字符"));
    }

    private ProjectRevisionWriter writer(ChatResponse... replies) {
        var queue = new ArrayDeque<>(List.of(replies));
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            var prompt = call.getArgument(0, Prompt.class);
            requests.add(json.readTree(prompt.getUserMessage().getText()));
            runIds.add(RunBudgetRegistry.find(Map.of()).runId());
            return queue.removeFirst();
        });
        var beans = mock(ApplicationContext.class);
        var client = ChatClient.builder(model).build();
        when(beans.getBean(anyString(), eq(ChatClient.class))).thenReturn(client);
        return new ProjectRevisionWriter(beans, new RunBudgetRegistry(), mock(ModelProviderAccess.class), json, "router-small");
    }

    private ChatResponse piece(String text, String join) {
        return response(json.createObjectNode().put("text", text).put("join", join).toString());
    }

    private static ChatResponse response(String text) { return reply(text, "stop"); }

    private static ChatResponse reply(String text, String finishReason) {
        var metadata = ChatGenerationMetadata.builder().finishReason(finishReason).build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text), metadata)));
    }
}
