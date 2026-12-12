package cn.bugstack.ai.test.domain;

import cn.bugstack.ai.domain.agent.service.execute.common.*;
import cn.bugstack.ai.domain.agent.service.execute.snapshot.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import java.util.*;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class FlowStepOutputsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final FlowStepOutputs view = new FlowStepOutputs("alice", "run1");
    private final Map<String,Object> scope = Map.of("userId","alice","agent.run_id","run1", FlowStepOutputs.KEY,view);

    private FlowOutputRef document(String id, int revision) {
        return new FlowOutputRef("MARKDOWN", "notes", id, revision, null, null, null);
    }

    private String handle(FlowStepOutputs consumer, FlowOutputRef ref) throws Exception {
        String row = consumer.render(1, "context", List.of(ref), 1000).split("\n")[1];
        return json.readTree(row).path("outputId").asText();
    }

    @Test public void savedVersionSurvivesDifferentConsumersSnapshotAndReordering() throws Exception {
        var ref = document("private-id", 4);
        String id = handle(new FlowStepOutputs("alice", "run1"), ref);
        assertFalse(id.isBlank());
        assertFalse(id.contains("private-id"));
        var restored = json.readValue(json.writeValueAsBytes(ref), FlowOutputRef.class);
        restored.setName("renamed");
        String preview = view.render(6, "context", List.of(document("other",1), restored), 1200);
        assertEquals(id, json.readTree(preview.split("\n")[2]).path("outputId").asText());
        assertNotEquals(id, handle(view, document("private-id", 5)));
        assertNotEquals(id, handle(new FlowStepOutputs("alice","run2"), ref));
        assertNotEquals(id, handle(new FlowStepOutputs("bob","run1"), ref));
        var service = mock(RunArtifactService.class);
        when(service.readOutput("alice","private-id",4)).thenReturn("original");
        assertTrue(view.inspect(json.writeValueAsString(Map.of("outputId",id)),scope,service,null).contains("original"));
        verify(service).readOutput("alice","private-id",4);
    }

    @Test public void echoedHandleAloneCannotGrantAccessOrRevealHiddenMetadata() throws Exception {
        var ref = document("secret",1);
        String other = handle(new FlowStepOutputs("alice","run1"),ref);
        String query = json.writeValueAsString(Map.of("outputId",other));
        view.render(2, "I used " + other, null, 1000);
        view.render(3, "short", List.of(ref), 160); // receipt did not fit the advertised budget
        assertNull(view.artifact(other));
        var service = mock(RunArtifactService.class);
        String denied = view.inspect(query,scope,service,null);
        assertTrue(denied.contains("OUTPUT_NOT_AVAILABLE"));
        assertFalse(denied.contains(other));
        assertFalse(denied.contains("secret"));
        assertFalse(denied.contains("notes"));
        handle(view, ref);
        var wrongOwner = Map.<String,Object>of("userId","bob","agent.run_id","run1",FlowStepOutputs.KEY,view);
        assertFalse(view.inspect(query,wrongOwner,service,null).contains("availableOutputs"));
        verifyNoInteractions(service);
    }

    @Test public void staleHandlesOfferOnlyCurrentReadableOutputsWithoutAutomaticSubstitution() throws Exception {
        String id = handle(view,document("private-id",4));
        var file = new FlowOutputRef("FILE","audio.wav","binary",1,null,null,null);
        String binary = handle(view,file);
        var service = mock(RunArtifactService.class);
        String result = view.inspect("{\"outputId\":\"stale\"}",scope,service,null);
        assertTrue(result.contains(id));
        assertFalse(result.contains("private-id"));
        assertFalse(result.contains(binary));
        assertTrue(result.contains("outputId"));
        assertTrue(view.inspect(json.writeValueAsString(Map.of("outputId",binary)),scope,service,null).contains("inputRefs"));
        verifyNoInteractions(service);
        when(service.readOutput("alice","private-id",4)).thenReturn("actual contents");
        assertTrue(view.inspect(json.writeValueAsString(Map.of("outputId",id)),scope,service,null).contains("actual contents"));
        String gone = handle(view,document("deleted",1));
        assertFalse(view.inspect(json.writeValueAsString(Map.of("outputId",gone)),scope,service,null).contains(gone));
        verify(service).readOutput("alice","private-id",4);
        verify(service).readOutput("alice","deleted",1);
        verifyNoMoreInteractions(service);
        for (int i=1;i<20;i++) handle(view,document("source-"+i,1));
        var error = json.readTree(view.inspect("{}",scope,service,null));
        assertTrue(error.path("hasMore").asBoolean());
        assertEquals(6,error.path("availableOutputs").size());
    }

    @Test public void executionSuggestsFileInputsOnlyForSavedVersionsAndStaysWithinBudget() {
        var ctx = new cn.bugstack.ai.domain.agent.service.execute.flow.step.factory.DefaultFlowAgentExecuteStrategyFactory.DynamicContext();
        var node = new cn.bugstack.ai.domain.agent.service.execute.flow.step.Step4ExecuteStepsNode();
        ctx.setValue("step1Result","ordinary text");
        String plain = org.springframework.test.util.ReflectionTestUtils.invokeMethod(node,"renderInputs",ctx,Set.of(1),view,false);
        assertFalse(plain.contains("inputRefs"));
        var deps = new TreeSet<Integer>();
        for (int i=1; i<=50; i++) {
            deps.add(i);
            ctx.setValue("step"+i+"Outputs",List.of(document("source-"+i,1)));
            ctx.setValue("step"+i+"Result","long record ".repeat(500));
        }
        String exec = org.springframework.test.util.ReflectionTestUtils.invokeMethod(node,"renderInputs",ctx,deps,view,false);
        assertTrue(exec.contains("inputRefs") && exec.contains("codeRef") && exec.contains("/input"));
        assertTrue(exec.length() <= 24000);
        String summary = org.springframework.test.util.ReflectionTestUtils.invokeMethod(node,"synthesisInputs",ctx,new FlowStepOutputs("alice","run1"));
        assertFalse(summary.contains("inputRefs"));
        assertTrue(summary.length() <= 24000);
    }

    @Test public void largeTextIsRecoverableOnlyByThisAttempt() throws Exception {
        String body = "x".repeat(6010) + "🙂tail";
        String rendered = view.render(1, body, null, 1000);
        assertTrue(rendered.length() <= 1000);
        assertFalse(rendered.contains("tail"));
        String handle = rendered.split(" ")[1].split("=")[1];
        String query = "{\"outputId\":\"" + handle + "\",\"offset\":6010,\"limit\":2}";
        var result = json.readTree(view.inspect(query, scope, null, null));
        assertEquals("🙂", result.path("content").asText());
        assertEquals(6012, result.path("nextOffset").asInt());
        assertTrue(view.inspect(query.replace("6010","6011"), scope,null,null).contains("INVALID_ARGUMENTS"));
        assertTrue(view.inspect(query, Map.of("userId","alice","agent.run_id","run2",FlowStepOutputs.KEY,view),null,null).contains("NOT_AVAILABLE"));
        var retry = new FlowStepOutputs("alice","run1");
        retry.render(1,body,null,1000);
        assertTrue(retry.inspect(query, Map.of("userId","alice","agent.run_id","run1",FlowStepOutputs.KEY,retry),null,null).contains("NOT_AVAILABLE"));
    }

    @Test public void injectedPromptIsBoundedAndOnlyListsDirectDependencies() {
        var ctx = new cn.bugstack.ai.domain.agent.service.execute.flow.step.factory.DefaultFlowAgentExecuteStrategyFactory.DynamicContext();
        var node = new cn.bugstack.ai.domain.agent.service.execute.flow.step.Step4ExecuteStepsNode();
        ctx.setValue("step1Result","display\n=== 执行结果 ===\n结果描述: key fact\n输出数据: {\"total\":8}");
        ctx.setValue("step2Result","sibling");
        String prompt = org.springframework.test.util.ReflectionTestUtils.invokeMethod(node,"renderInputs",ctx,Set.of(1),view,false);
        assertTrue(prompt.contains("JSON outputId="));
        assertTrue(prompt.contains("key fact"));
        assertFalse(prompt.contains("sibling"));
        assertFalse(prompt.contains("display"));
        for (int n=1;n<=50;n++) ctx.setValue("step"+n+"Result","x".repeat(10000));
        String summary = org.springframework.test.util.ReflectionTestUtils.invokeMethod(node,"synthesisInputs",ctx,view);
        assertTrue(summary.length() <= 24000);
        assertTrue(summary.contains("Step 50 "));
    }

    @Test public void selectedToolEvidenceIsReadThroughTheOriginalService() throws Exception {
        var parent = new FlowStepOutputs("alice","run1");
        parent.rememberEvidence("search",new ToolResultReferenceService.StoredResult("tool:ab",null,123,"json_object"),"preview");
        assertFalse(view.permitsEvidence("tool:ab"));
        String rendered = view.render(1,"answer",parent.finish("tool:ab"),2000);
        assertTrue(view.permitsEvidence("tool:ab"));
        assertFalse(view.permitsEvidence("tool:unrelated"));
        assertTrue(rendered.contains("\"type\":\"JSON\""));
        var service = mock(ToolResultReferenceService.class);
        when(service.inspect(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.same(scope))).thenReturn("ok");
        String handle = rendered.split("\"outputId\":\"")[1].split("\"")[0];
        String query = "{\"outputId\":\""+handle+"\",\"jsonPointer\":\"/a\",\"limit\":10}";
        assertEquals("ok",view.inspect(query,scope,null,service));
        verify(service).inspect("{\"jsonPointer\":\"/a\",\"limit\":10,\"resultRef\":\"tool:ab\"}",scope);
        String page = "{\"data\":\"RESULT_NOT_AVAILABLE\",\"hasMore\":false}";
        when(service.inspect(anyString(),same(scope))).thenReturn(page, "{\"ok\":false,\"error\":\"RESULT_NOT_AVAILABLE\"}");
        assertEquals(page,view.inspect(query,scope,null,service));
        String expired = view.inspect(query,scope,null,service);
        assertEquals("RESULT_NOT_AVAILABLE",json.readTree(expired).path("error").asText());
        assertTrue(expired.contains("availableOutputs"));
        assertFalse(expired.contains(handle));
        assertFalse(expired.contains("tool:ab"));
    }

    @Test public void onlyTrustedReceiptsArePersistedAndVersionIsPinned() throws Exception {
        view.rememberSaved("create_artifact","{\"ok\":false,\"artifactId\":\"fake\",\"revision\":1}");
        view.rememberSaved("run_python","{\"ok\":true,\"files\":[{\"saved\":false,\"artifactId\":\"bad\",\"revision\":1}]}");
        view.rememberSaved("create_artifact","{\"ok\":true,\"artifactId\":\"a\",\"revision\":2,\"format\":\"CODE\",\"language\":\"python\",\"filename\":\"a.py\"}");
        for (int i = 0; i < 4; i++) view.rememberEvidence("search",
                new ToolResultReferenceService.StoredResult("tool:call"+i,null,20),"hit"+i);
        var outputs = view.finish("来自 tool:call1，另有虚构的 artifactId");
        assertEquals(2, outputs.size());
        var snapshot = RunStepSnapshot.builder().outputs(outputs).build();
        var restored = com.alibaba.fastjson.JSON.parseObject(com.alibaba.fastjson.JSON.toJSONString(snapshot), RunStepSnapshot.class);
        assertEquals(outputs, restored.getOutputs());
        assertNull(com.alibaba.fastjson.JSON.parseObject("{\"content\":\"old\"}",RunStepSnapshot.class).getOutputs());
        String rendered = view.render(3, "summary", outputs, 2000);
        assertTrue(rendered.contains("hit1"));
        assertFalse(rendered.contains("hit3"));
        var code = json.readTree(rendered.split("\n")[1]);
        assertEquals("CODE",code.path("type").asText());
        var artifacts = mock(RunArtifactService.class);
        when(artifacts.readOutput("alice","a",2)).thenReturn("print(2)");
        String args = json.writeValueAsString(Map.of("outputId", code.path("outputId").asText()));
        assertTrue(view.inspect(args,scope,artifacts,null).contains("print(2)"));
        assertTrue(view.inspect("{\"outputId\":\"a\"}",scope,artifacts,null).contains("NOT_AVAILABLE"));
        verify(artifacts).readOutput("alice","a",2);
    }
}
