package cn.bugstack.ai.test.domain;

import cn.bugstack.ai.domain.agent.service.execute.common.RunDelivery;
import org.junit.Test;
import static org.junit.Assert.*;

public class RunDeliveryTest {
    private static String receipt(String id, int version) {
        return "{\"ok\":true,\"format\":\"CODE\",\"title\":\"script\",\"artifactId\":\""+id+"\",\"revision\":"+version
                +",\"content\":\"do not forward\",\"previewUrl\":\"do not forward\"}";
    }

    @Test public void onlyReviewedCurrentVersionsAreReusedAndContentIsNotForwarded() throws Exception {
        RunDelivery d = new RunDelivery();
        d.observe("create_artifact",receipt("first",2));
        d.observe("create_artifact",receipt("first",1));
        d.observe("create_artifact",receipt("second",1));
        assertFalse(d.handoff().reviewedDelivery());
        d.reviewed("VERIFIED_PASS");
        assertTrue(d.handoff().reviewedDelivery());
        String manifest = d.handoff().manifest();
        assertFalse(manifest.contains("do not forward"));
        var saved = new com.fasterxml.jackson.databind.ObjectMapper().readTree(manifest).path("saved");
        assertEquals(2,saved.size());
        assertEquals("first",saved.get(0).path("artifactId").asText());
        assertEquals(2,saved.get(0).path("revision").asInt());
        assertEquals("second",saved.get(1).path("artifactId").asText());
        d.observe("create_artifact",receipt("first",3));
        assertFalse("an earlier review does not cover a new version",d.handoff().reviewedDelivery());
        d.reviewed("VERIFIED_OPTIMIZE");
        assertTrue(d.handoff().reviewedDelivery());
    }

    @Test public void fileOnlyPartialUnverifiedAndTruncatedDeliveriesKeepTheFallback() {
        RunDelivery d = new RunDelivery();
        d.observe("run_python","{\"ok\":true,\"files\":[{\"saved\":true,\"artifactId\":\"asset\",\"name\":\"a.png\",\"revision\":1}]}");
        d.reviewed("VERIFIED_PASS");
        assertTrue(d.handoff().manifest().contains("a.png"));
        assertFalse(d.handoff().reviewedDelivery());
        d.observe("create_artifact",receipt("one",1));
        d.reviewed("VERIFIED_FAIL");
        d.reviewed("VERIFIED_PASS");
        assertFalse("an old intermediate artifact cannot lock a later round",d.handoff().reviewedDelivery());
        d.observe("create_artifact",receipt("one",2));
        d.observe("create_artifact","{\"ok\":false,\"error\":\"INVALID_ARGUMENTS\"}");
        d.reviewed("VERIFIED_PASS");
        assertFalse(d.handoff().reviewedDelivery());

        RunDelivery many = new RunDelivery();
        for (int i=0;i<15;i++) many.observe("create_artifact",receipt("doc-"+i,1));
        many.reviewed("VERIFIED_PASS");
        assertFalse(many.handoff().reviewedDelivery());
        assertTrue(many.handoff().manifest().contains("\"omitted\":true"));
        assertEquals(15,many.snapshot().get("savedVersions"));
    }

    @Test public void successReviewAndPersistenceAreIndependent() {
        RunDelivery d = new RunDelivery();
        d.reviewed("VERIFIED_PASS");
        d.observe("untrusted_mcp","{\"ok\":true,\"artifactId\":\"bad\",\"revision\":1}");
        d.observe("run_python","{\"ok\":true,\"stdout\":\"已保存\",\"files\":[]}");
        assertEquals("NO_RECORD",d.snapshot().get("status"));
        d.observe("create_artifact","{\"ok\":false,\"error\":\"INVALID_ARGUMENTS\"}");
        assertEquals("NOT_SAVED",d.snapshot().get("status"));
        for (int i=0;i<2;i++) d.observe("create_artifact","{\"ok\":true,\"artifactId\":\"a\",\"revision\":2}");
        d.observe("run_python","{\"files\":[{\"saved\":true,\"artifactId\":\"b\",\"revision\":1},{\"saved\":false}]}");
        assertEquals("SAVED_WITH_ERRORS", d.snapshot().get("status"));
        assertEquals(2,d.snapshot().get("savedVersions"));
        assertEquals(2,d.snapshot().get("unsavedAttempts"));
        assertEquals("VERIFIED_PASS",d.snapshot().get("review"));
    }
    @Test public void evaluationNeverCountsAsPersonalDelivery() {
        RunDelivery d = new RunDelivery();
        d.observe("create_artifact","{\"ok\":false,\"evaluationCheck\":true}");
        d.observe("run_python","{\"files\":[{\"saved\":false,\"evaluationCheck\":false}]}");
        assertEquals(0,d.snapshot().get("savedVersions"));
        assertEquals("EVAL_ONLY", d.snapshot().get("status"));
        assertEquals(1,d.snapshot().get("checksPassed"));
        assertEquals(1,d.snapshot().get("checksFailed"));
        assertTrue(d.handoff().manifest().isEmpty());
        assertFalse(d.handoff().reviewedDelivery());
    }
}
