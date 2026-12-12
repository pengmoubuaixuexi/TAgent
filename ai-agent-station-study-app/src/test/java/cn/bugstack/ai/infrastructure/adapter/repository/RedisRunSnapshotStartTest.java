package cn.bugstack.ai.infrastructure.adapter.repository;

import cn.bugstack.ai.domain.agent.model.entity.ExecuteCommandEntity;
import cn.bugstack.ai.domain.agent.service.execute.snapshot.RunSnapshot;
import com.alibaba.fastjson.JSON;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** A run without images or attachments must still store a readable snapshot. */
public class RedisRunSnapshotStartTest {

    @Test @SuppressWarnings("unchecked")
    public void runWithoutAttachmentsStoresParsableSnapshot() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForList()).thenReturn(mock(ListOperations.class));
        RedisRunSnapshotService service = RedisToolEvidenceAccessTest.service(redis);

        service.startRun(ExecuteCommandEntity.builder().runId("run-a").userId("alice").sessionId("s1")
                .aiAgentId("8011").message("今天天气怎么样").images(java.util.List.of()).attachments(java.util.List.of()).build(), "ROUTING", "测试Agent");

        ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq("agent:run:snapshot:run-a"), stored.capture(), any(Duration.class));
        assertFalse(stored.getValue(), stored.getValue().contains("$ref"));
        RunSnapshot snapshot = JSON.parseObject(stored.getValue(), RunSnapshot.class);
        assertEquals("alice", snapshot.getUserId());
        assertTrue(snapshot.getImages().isEmpty());
        assertTrue(snapshot.getAttachments().isEmpty());
    }

    @Test @SuppressWarnings("unchecked")
    public void concurrentStepReceiptsSurviveAndEvalPollsOnlyStatus() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForList()).thenReturn(mock(ListOperations.class));
        var data = new java.util.concurrent.ConcurrentHashMap<String,String>();
        doAnswer(inv -> { data.put(inv.getArgument(0),inv.getArgument(1)); return null; })
                .when(values).set(anyString(),anyString(),any(Duration.class));
        when(values.getAndExpire(anyString(),any(Duration.class))).thenAnswer(inv -> data.get(inv.getArgument(0)));
        when(values.get(anyString())).thenAnswer(inv -> data.get(inv.getArgument(0)));
        RedisRunSnapshotService service = RedisToolEvidenceAccessTest.service(redis);
        service.startRun(ExecuteCommandEntity.builder().runId("r").userId("alice").sessionId("eval-1").build(),"FLOW","agent");
        var pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        try {
            var futures = java.util.stream.IntStream.rangeClosed(1,12).mapToObj(i -> pool.submit(() ->
                service.recordStepWithOutputs("r","step"+i,"test","flow_step4_execution",i,"text"+i,"COMPLETED",
                        java.util.List.of(new cn.bugstack.ai.domain.agent.service.execute.snapshot.FlowOutputRef(
                                "CODE","a.py","a"+i,1,"python",null,null))))).toList();
            for (var future : futures) future.get(10,java.util.concurrent.TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
        RunSnapshot snapshot = JSON.parseObject(data.get("agent:run:snapshot:r"),RunSnapshot.class);
        assertEquals(12,snapshot.getSteps().size());
        snapshot.getSteps().forEach(step -> assertEquals("a"+step.getStepNo(),step.getOutputs().get(0).getArtifactId()));
        assertEquals("RUNNING",service.findStatus("r").orElseThrow());
        service.markStatus("r","COMPLETED",null);
        clearInvocations(redis,values);
        assertEquals("COMPLETED",service.findStatus("r").orElseThrow());
        verify(values).get("agent:run:snapshot:status:r");
        verifyNoMoreInteractions(values);
        verify(redis,never()).opsForHash();
        data.remove("agent:run:snapshot:status:r");
        assertEquals("COMPLETED",service.findStatus("r").orElseThrow());
    }
}
