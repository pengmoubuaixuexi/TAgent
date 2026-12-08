package cn.bugstack.ai.trigger.project;

import cn.bugstack.ai.domain.agent.adapter.repository.IRunHistoryRepository;
import cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry;
import cn.bugstack.ai.domain.agent.service.model.ModelProviderAccess;
import cn.bugstack.ai.domain.agent.service.model.ModelInvocationScope;
import cn.bugstack.ai.trigger.eval.EvalDatasetService;
import cn.bugstack.ai.trigger.workspace.WorkspaceOutcomeService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Before;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ProjectArtifactRevisionTest {
    private static final String USER = "alice";
    private static final String BODY = "# 简报\r\n\r\n准确率为 80%。\r\n\r\n附录 🛰️ 保留原样。\r\n";
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private ProjectSpaceService projects;
    private ProjectArtifactService service;
    private ProjectRevisionWriter writer;
    private WorkspaceOutcomeService outcomes;
    private String project, artifact, source;
    private final ObjectMapper json = new ObjectMapper();

    @Before public void setup() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        db = new JdbcTemplate(ds);
        db.execute("CREATE TABLE admin_user(user_id VARCHAR PRIMARY KEY,status INT)");
        db.update("INSERT INTO admin_user VALUES('alice',1)");
        db.execute("CREATE TABLE ai_run_history(run_id VARCHAR PRIMARY KEY,user_id VARCHAR,session_id VARCHAR)");
        db.update("INSERT INTO ai_run_history VALUES('r','alice','s')");
        db.execute("CREATE TABLE ai_chat_file_run(attachment_id VARCHAR,run_id VARCHAR)");
        for (String file : List.of("V069__artifacts_feedback.sql", "V076__project_spaces.sql",
                "V077__project_citations.sql", "V078__project_source_originals.sql")) {
            Path dir = Path.of("../docs/dev-ops/sql-migrations");
            if (!Files.isDirectory(dir)) dir = Path.of("docs/dev-ops/sql-migrations");
            try (var entries = Files.list(dir)) {
                Path path = entries.filter(p -> p.getFileName().toString().startsWith(file.substring(0,5))).findFirst().orElseThrow();
                String ddl = Files.readString(path).replaceAll("(?m)^\\s*--[^\\r\\n]*", "")
                        .replace("JSON NOT NULL", "CLOB NOT NULL")
                        .replaceAll(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4(?: COLLATE=utf8mb4_bin)?", "");
                for (String sql : ddl.split(";")) if (!sql.isBlank()) db.execute(sql);
            }
        }
        for (String column : List.of("source_kind VARCHAR", "source_run_id VARCHAR", "base_revision INT",
                "source_attachment_id VARCHAR", "source_call_hash VARCHAR"))
            db.execute("ALTER TABLE ai_run_artifact_revision ADD " + column);
        var history = mock(IRunHistoryRepository.class);
        when(history.findOwned(USER, "r")).thenReturn(Optional.of(Map.of("agentId","writer","agentVersion",1)));
        outcomes = new WorkspaceOutcomeService(db, history, mock(EvalDatasetService.class), json);
        projects = new ProjectSpaceService(db, null, null, new cn.bugstack.ai.infrastructure.adapter.repository.attachment.ChatFileParser());
        writer = mock(ProjectRevisionWriter.class);
        service = new ProjectArtifactService(db, projects, outcomes, new ProjectQuoteDiscovery(db), writer, json);
        project = projects.create(USER, "实验").id();
        db.update("INSERT INTO ai_project_session(project_id,owner_user_id,session_id) VALUES(?,?,?)",project,USER,"s");
        var request = json.createObjectNode().put("format","MARKDOWN").put("runId","r").put("title","组会汇报");
        request.putObject("content").put("markdown",BODY);
        artifact = (String) tx.execute(t -> outcomes.save(USER,null,request)).get("artifactId");
        source = tx.execute(t -> projects.addSource(USER,project,file("metric,value\naccuracy,0.80\n"))).id();
    }

    private MockMultipartFile file(String text) {
        return new MockMultipartFile("file","experiment.csv","text/csv",text.getBytes(StandardCharsets.UTF_8));
    }

    private void bind(String quote, int index) {
        tx.executeWithoutResult(t -> service.bind(USER,project,artifact, new ProjectArtifactService.CitationRequest(1,index,source,1,quote)));
    }

    private void replace(int version, String body) {
        tx.executeWithoutResult(t -> projects.replaceSource(USER,project,source,version,file(body)));
    }

    @Test public void newSourceHighlightsOnlyVerifiedFactAndAcceptedEditPersistsExactlyOneRevision() {
        bind("accuracy,0.80", 1);
        replace(1, "metric,value\naccuracy,0.90\n");
        var impacts = service.impacts(USER,project,source);
        assertEquals(1, impacts.size());
        var impact = impacts.get(0);
        assertEquals("CHANGED",impact.status());
        assertEquals("accuracy,0.90", impact.currentQuote());
        when(writer.draft(eq(USER),eq("准确率为 80%。"),anyString(),eq("accuracy,0.80"),eq("accuracy,0.90")))
                .thenReturn("准确率为 90%。");
        var preview = service.preview(USER,project,artifact,new ProjectArtifactService.Edit(1,1,null,impact.id(),2,null,null,null));
        assertEquals(1, outcomes.revisions(USER,artifact).size());
        var accept = new ProjectArtifactService.Edit(1,1,null,impact.id(),2,preview.newQuote(),preview.before(),preview.replacement());
        var saved = tx.execute(t -> service.apply(USER,project,artifact,accept));
        assertEquals(2, saved.revision());
        assertEquals(2, saved.citations().get(0).sourceVersion());
        assertEquals(BODY, markdown(1));
        assertEquals(BODY.replace("80%","90%"),markdown(2));
        assertTrue(service.impacts(USER,project,source).isEmpty());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> tx.execute(t -> service.apply(USER,project,artifact,accept))).getStatusCode().value());
    }

    @Test public void sourceChangedDuringReviewOrIncorrectNewQuoteCannotCommit() {
        bind("accuracy,0.80",1);
        replace(1, "accuracy,0.90\n");
        var change = service.impacts(USER,project,source).get(0);
        var edit = new ProjectArtifactService.Edit(1,1,null,change.id(),2,change.currentQuote(),"准确率为 80%。","准确率为 90%。");
        replace(2, "accuracy,0.95\n");
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> tx.execute(t -> service.apply(USER,project,artifact,edit))).getStatusCode().value());
        var forged = new ProjectArtifactService.Edit(1,1,null,change.id(),3,"accuracy,1.00",edit.before(),"准确率为 100%。");
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> tx.execute(t -> service.apply(USER,project,artifact,forged))).getStatusCode().value());
        assertEquals(1,outcomes.revisions(USER,artifact).size());
    }

    @Test public void projectAndSourceBoundariesAndUnchangedOrAmbiguousEvidence() {
        assertThrows(ResponseStatusException.class, () -> service.document("bob",project,artifact));
        String other = projects.create(USER,"独立项目").id();
        assertThrows(ResponseStatusException.class, () -> service.document(USER,other,artifact));
        assertThrows(ResponseStatusException.class, () -> bind("fabricated",1));
        bind("accuracy,0.80",1);
        replace(1,"notes,updated\naccuracy,0.80\n");
        assertTrue(service.impacts(USER,project,null).isEmpty());
        replace(2,"accuracy,0.90\naccuracy,0.95\n");
        var missing = service.impacts(USER,project,null).get(0);
        assertEquals("MISSING",missing.status());
        assertNull(missing.currentQuote());
    }

    @Test public void automaticRunCitationAppearsBeforeOpeningDocumentAndSurvivesConfirmedRevision() {
        String withQuote = BODY.replace("准确率为 80%。", "原始实验记录为“accuracy,0.80”。");
        db.update("UPDATE ai_run_artifact_revision SET content_json=?,source_kind='AGENT',source_run_id='r' WHERE artifact_id=?",
                json.createObjectNode().put("markdown",withQuote).toString(), artifact);
        db.update("INSERT INTO ai_project_source_attachment VALUES('attached',?,1)",source);
        db.update("INSERT INTO ai_chat_file_run VALUES('attached','r')");
        replace(1, "metric,value\naccuracy,0.90\n");
        var change = service.impacts(USER,project,source).get(0);
        var edit = new ProjectArtifactService.Edit(1,1,null,change.id(),2,change.currentQuote(),
                "原始实验记录为“accuracy,0.80”。","本次实测准确率为 90%。");
        var document = tx.execute(t -> service.apply(USER,project,artifact,edit));
        assertEquals("CURRENT",document.citations().get(0).status());
        assertEquals(2,document.citations().get(0).sourceVersion());
        replace(2,"metric,value\naccuracy,0.95\n");
        assertEquals("accuracy,0.95",service.impacts(USER,project,source).get(0).currentQuote());
    }

    @Test public void simultaneousConfirmationsCannotOverwriteTheWinningRevision() throws Exception {
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var writes = new ArrayList<Future<Integer>>();
            for (String replacement : List.of("草稿甲。","草稿乙。")) writes.add(pool.submit(() -> {
                start.await(5,TimeUnit.SECONDS);
                try {
                    var edit = new ProjectArtifactService.Edit(1,1,null,null,null,null,"准确率为 80%。",replacement);
                    tx.executeWithoutResult(t -> service.apply(USER,project,artifact,edit));
                    return 200;
                } catch (ResponseStatusException conflict) {return conflict.getStatusCode().value();}
            }));
            start.countDown();
            assertEquals(Set.of(200,409),Set.of(writes.get(0).get(10,TimeUnit.SECONDS),writes.get(1).get(10,TimeUnit.SECONDS)));
            assertEquals(2, outcomes.revisions(USER,artifact).size());
            assertEquals(BODY,markdown(1));
        } finally {pool.shutdownNow();}
    }

    @Test public void blockSelectionPreservesFencedContentAndBlankSeparators() {
        String fence = "~".repeat(3);
        String code = fence + "py\r\nx=1\r\n\r\nprint(x)\r\n" + fence;
        String original = "# 标题\r\n" + code + "\r\n\r\n  最后。  \r\n";
        var blocks = ProjectMarkdown.paragraphs(original);
        assertEquals(3,blocks.size());
        assertEquals(code,blocks.get(1).text());
        assertEquals(original.replace("最后","修改"),ProjectMarkdown.replace(original,blocks.get(2),"  修改。  "));
        assertEquals("accuracy,0.805",ProjectMarkdown.currentQuote("accuracy,0.80","accuracy,0.80","accuracy,0.805"));
        assertEquals("准确率达到 81.5%",ProjectMarkdown.currentQuote("结果：准确率达到 80%。","准确率达到 80%","结果：准确率达到 81.5%。"));
        assertNull(ProjectMarkdown.currentQuote("准确率达到 80%","准确率达到 80%","A准确率达到 81%。B准确率达到 82%。"));
        assertNull(ProjectMarkdown.currentQuote("标准 400 元","400","标准 4000 元"));
    }

    @Test public void previewCannotAcquireModelWhenUserDisallowsAuxiliaryRequests() {
        var beans = mock(ApplicationContext.class);
        var access = mock(ModelProviderAccess.class);
        doAnswer(call -> {
            assertEquals(USER,ModelInvocationScope.currentUser());
            assertNotNull(RunBudgetRegistry.find(Map.of()));
            throw new SecurityException("denied");
        }).when(access).requirePlatformAuxiliary(USER,"PROJECT_REVISION");
        var governed = new ProjectRevisionWriter(beans,new RunBudgetRegistry(),access,json,"router-small");
        assertThrows(SecurityException.class, () -> governed.draft(USER,"旧段落","改写",null,null));
        verifyNoInteractions(beans);
        assertNull(RunBudgetRegistry.find(Map.of()));
    }

    @Test public void previewRejectsDraftThatWouldAbsorbAnAdjacentParagraph() {
        when(writer.draft(USER, "准确率为 80%。", "改写", null, null)).thenReturn("```\n未闭合的代码块");
        var request = new ProjectArtifactService.Edit(1, 1, "改写", null, null, null, null, null);

        var malformed = assertThrows(ResponseStatusException.class, () -> service.preview(USER, project, artifact, request));

        assertEquals(400, malformed.getStatusCode().value());
        assertTrue(malformed.getReason().contains("Markdown 段落边界"));
        assertEquals(BODY, markdown(1));
        assertEquals(1, outcomes.revisions(USER, artifact).size());
    }

    private String markdown(int revision) {
        return ((com.fasterxml.jackson.databind.JsonNode)outcomes.artifact(USER,artifact,revision).get("content")).path("markdown").asText();
    }
}
