package cn.bugstack.ai.test.project;

import cn.bugstack.ai.infrastructure.adapter.repository.attachment.ChatFileParser;
import cn.bugstack.ai.infrastructure.adapter.repository.attachment.ChatFileService;
import cn.bugstack.ai.infrastructure.dao.IConversationOwnerDao;
import cn.bugstack.ai.trigger.project.ProjectSpaceController;
import cn.bugstack.ai.trigger.project.ProjectSpaceService;
import cn.bugstack.ai.trigger.security.ConversationAccess;
import org.apache.ibatis.session.Configuration;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.Before;
import org.junit.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

public class ProjectSpaceServiceTest {
    private ProjectSpaceService projects;
    private ChatFileService chatFiles;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private String project;

    @Before @SuppressWarnings("unchecked")
    public void setup() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;VARIABLE_BINARY=TRUE;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        Path ddl = Path.of("docs/dev-ops/sql-migrations/V076__project_spaces.sql");
        if (!Files.exists(ddl)) ddl = Path.of("..").resolve(ddl);
        new ResourceDatabasePopulator(new FileSystemResource(ddl),
                new FileSystemResource(ddl.resolveSibling("V078__project_source_originals.sql"))).execute(source);
        db.execute("CREATE TABLE auth_conversation_owner(conversation_id VARCHAR PRIMARY KEY,user_id VARCHAR)");
        db.execute("CREATE TABLE ai_chat_memory(conversation_id VARCHAR,user_id VARCHAR)");
        db.execute("CREATE TABLE ai_run_history(session_id VARCHAR,user_id VARCHAR)");
        var config = new Configuration();
        config.addMapper(IConversationOwnerDao.class);
        var factory = new SqlSessionFactoryBean();
        factory.setConfiguration(config);
        factory.setDataSource(source);
        var owners = new SqlSessionTemplate(factory.getObject()).getMapper(IConversationOwnerDao.class);
        chatFiles = mock(ChatFileService.class);
        projects = new ProjectSpaceService(db, new ConversationAccess(owners, mock(ObjectProvider.class)), chatFiles, new ChatFileParser());
        project = projects.create("alice", "论文实验").id();
    }

    @Test public void onlyOwnedExistingChatsAndServerGeneratedChatsCanBeAttached() {
        db.update("INSERT INTO ai_run_history VALUES('existing','alice'),('other','bob')");
        assertEquals("existing", transaction(() -> projects.attachSession("alice", project, "default:alice:existing")).sessionId());
        assertEquals(project, projects.forSession("alice", "alice:existing").id());
        assertNull(projects.forSession("bob", "existing"));
        assertEquals(403, failure(() -> transaction(() -> projects.attachSession("alice", project, "other"))));
        assertEquals(403, failure(() -> transaction(() -> projects.attachSession("alice", project, "unclaimed"))));
        String fresh = transaction(() -> projects.attachSession("alice", project, null)).sessionId();
        assertEquals("alice", db.queryForObject("SELECT user_id FROM auth_conversation_owner WHERE conversation_id=?", String.class, fresh));
        transaction(() -> projects.attachSession("alice", project, fresh));
        assertEquals(2, projects.detail("alice", project).sessions().size());
        String second = projects.create("alice", "第二个项目").id();
        assertEquals(409, failure(() -> transaction(() -> projects.attachSession("alice", second, fresh))));
        assertEquals(404, failure(() -> projects.detail("bob", project)));
        assertTrue(projects.list("bob").isEmpty());
    }

    @Test public void immutableSnapshotAndChatCopyKeepTheExactSelectedVersion() throws Exception {
        var old = transaction(() -> projects.addSource("alice", project, file("报告.md", "\uFEFF实验 A\r\n结果 80.3%")));
        var next = transaction(() -> projects.replaceSource("alice", project, old.id(), 1, file("修订.md", "实验 A\n结果 81.2%")));
        assertEquals("修订.md", next.name());
        assertEquals(List.of(2, 1), projects.versions("alice", project, old.id()).stream().map(ProjectSpaceService.Source::version).toList());
        assertEquals("实验 A\n结果 81.2%", projects.sourceVersion("alice", project, old.id(), 0).text());
        assertEquals(404, failure(() -> projects.sourceVersion("bob", project, old.id(), 1)));
        String other = projects.create("alice", "另一个项目").id();
        assertEquals(404, failure(() -> projects.sourceVersion("alice", other, old.id(), 1)));
        when(chatFiles.upload(eq("alice"), any())).thenAnswer(call -> {
            MultipartFile snapshot = call.getArgument(1);
            assertEquals("报告.md", snapshot.getOriginalFilename());
            assertEquals("实验 A\n结果 80.3%", new String(snapshot.getBytes(), StandardCharsets.UTF_8));
            return Map.of("attachmentId", "f_snapshot");
        });
        assertEquals("f_snapshot", projects.copyAttachment("alice", project, old.id(), 1).get("attachmentId"));
        assertEquals(Integer.valueOf(1), db.queryForObject("SELECT version_no FROM ai_project_source_attachment WHERE attachment_id='f_snapshot'", Integer.class));
        assertEquals(404, failure(() -> projects.copyAttachment("bob", project, old.id(), 1)));
        verify(chatFiles, times(1)).upload(anyString(), any());
    }

    @Test public void concurrentReplacementsHaveOneWinnerAndRetainBothVersions() throws Exception {
        var first = transaction(() -> projects.addSource("alice", project, file("data.csv","before")));
        var pool = Executors.newFixedThreadPool(2);
        var gate = new CountDownLatch(1);
        try {
            List<Future<Integer>> writes = new ArrayList<>();
            for (String value : List.of("80.5", "83.0")) {
                writes.add(pool.submit(() -> {
                    gate.await();
                    try {
                        return transaction(() -> projects.replaceSource("alice", project, first.id(), 1, file("data.csv", value))).version();
                    } catch (ResponseStatusException error) {
                        return error.getStatusCode().value();
                    }
                }));
            }
            gate.countDown();
            List<Integer> results = List.of(writes.get(0).get(10, TimeUnit.SECONDS), writes.get(1).get(10, TimeUnit.SECONDS));
            assertTrue(results.containsAll(List.of(2, 409)));
            assertEquals(2, projects.versions("alice", project, first.id()).size());
            assertEquals("before", projects.sourceVersion("alice", project, first.id(), 1).text());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void attachmentBeingParsedRetainsItsOriginWhenNewVersionIsUploaded() throws Exception {
        var old = transaction(() -> projects.addSource("alice", project, file("summary.md", "old")));
        var busy = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        when(chatFiles.upload(eq("alice"), any())).thenAnswer(call -> {
            busy.countDown();
            assertTrue(resume.await(10, TimeUnit.SECONDS));
            MultipartFile upload = call.getArgument(1);
            assertEquals("old", new String(upload.getBytes(), StandardCharsets.UTF_8));
            return Map.of("attachmentId", "f_in_flight");
        });
        try {
            var copy = executor.submit(() -> projects.copyAttachment("alice", project, old.id(), 0));
            assertTrue(busy.await(10, TimeUnit.SECONDS));
            transaction(() -> projects.replaceSource("alice", project, old.id(), 1, file("summary.md","new")));
            resume.countDown();
            copy.get(10, TimeUnit.SECONDS);
            assertEquals(Integer.valueOf(1), db.queryForObject("SELECT version_no FROM ai_project_source_attachment WHERE attachment_id='f_in_flight'",Integer.class));
            assertEquals("new", projects.sourceVersion("alice",project,old.id(),0).text());
        } finally {
            resume.countDown();
            executor.shutdownNow();
        }
    }

    @Test public void simultaneousUploadsToDifferentProjectsShareOneQuota() throws Exception {
        ReflectionTestUtils.setField(projects, "maxBytesPerUser", 4L);
        var other = projects.create("alice", "其他项目");
        var gate = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (String target : List.of(project, other.id())) {
                results.add(pool.submit(() -> {
                    gate.await();
                    try {
                        return transaction(() -> projects.addSource("alice", target, file("test.txt", "data"))).version();
                    } catch (ResponseStatusException e) {
                        return e.getStatusCode().value();
                    }
                }));
            }
            gate.countDown();
            assertTrue(List.of(results.get(0).get(10, TimeUnit.SECONDS), results.get(1).get(10, TimeUnit.SECONDS))
                    .containsAll(List.of(1, 413)));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ai_project_source",Integer.class).intValue());
            assertEquals(4, db.queryForObject("SELECT used_bytes FROM ai_project_storage_usage",Integer.class).intValue());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void totalQuotaIncludesVersionsAcrossProjectsAndFailedWritesRollBack() {
        ReflectionTestUtils.setField(projects, "maxBytesPerUser", 10L);
        var first = transaction(() -> projects.addSource("alice", project, file("r.md", "12345")));
        var other = projects.create("alice", "第二个项目");
        transaction(() -> projects.addSource("alice", other.id(), file("b.txt", "67890")));
        assertEquals(413, failure(() -> transaction(() -> projects.replaceSource("alice", project, first.id(), 1, file("a.txt", "x")))));
        assertEquals(1, projects.detail("alice", project).sources().get(0).version());
        assertEquals(413, failure(() -> transaction(() -> projects.addSource("alice", project, file("new.txt", "x")))));
        assertEquals(1, projects.detail("alice", project).sources().size());
        assertEquals(Long.valueOf(10), db.queryForObject("SELECT used_bytes FROM ai_project_storage_usage WHERE owner_user_id='alice'", Long.class));
        var bob = projects.create("bob", "独立配额");
        transaction(() -> projects.addSource("bob", bob.id(), file("b.txt", "ok")));
    }

    @Test public void controllerReadsCanonicalTextAndRejectsUnsupportedInputs() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new ProjectSpaceController(projects)).build();
        var auth = new UsernamePasswordAuthenticationToken("alice", null, List.of());
        mvc.perform(get("/api/v1/projects")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/projects/for-session/absent").principal(auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0000")).andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(multipart("/api/v1/projects/{id}/sources",project).file(file("a.exe","x")).principal(auth))
                .andExpect(status().isBadRequest());
        mvc.perform(multipart("/api/v1/projects/{id}/sources",project)
                        .file(new MockMultipartFile("file","bad.md",null,new byte[]{(byte)0xff})).principal(auth))
                .andExpect(status().isBadRequest());
        mvc.perform(multipart("/api/v1/projects/{id}/sources",project)
                        .file(new MockMultipartFile("file","large.md",null,new byte[ProjectSpaceService.MAX_SOURCE_BYTES + 1])).principal(auth))
                .andExpect(status().isPayloadTooLarge());
        var md = transaction(() -> projects.addSource("alice", project, file("notes.md", "\uFEFF# 结果\r\n正文")));
        mvc.perform(get("/api/v1/projects/{id}/sources/{source}/versions/0",project,md.id()).principal(auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.text").value("# 结果\n正文"));
    }

    @Test public void removalReleasesSnapshotBytesAndKeepsOtherProjectsAndOriginalChat() {
        var old = transaction(() -> projects.addSource("alice", project, file("res.md", "中é")));
        transaction(() -> projects.replaceSource("alice", project, old.id(), 1, file("new.md", "🧪")));
        db.update("INSERT INTO ai_project_source_attachment VALUES('f_link',?,1)",old.id());
        String kept = projects.create("alice", "保留的项目").id();
        transaction(() -> projects.addSource("alice", kept, file("b.md", "xyz")));
        String chat = transaction(() -> projects.attachSession("alice", project, null)).sessionId();
        db.update("INSERT INTO ai_run_history VALUES(?,'alice')",chat);
        String bob = projects.create("bob", "独立账号").id();
        transaction(() -> projects.addSource("bob", bob, file("c.md", "hey")));
        assertEquals(404, failure(() -> transaction(() -> { projects.deleteProject("bob", project); return null; })));
        transaction(() -> { projects.deleteProject("alice", project); return null; });
        assertNull(projects.forSession("alice", chat));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ai_run_history WHERE session_id=?",Integer.class,chat).intValue());
        assertEquals(3, db.queryForObject("SELECT used_bytes FROM ai_project_storage_usage WHERE owner_user_id='alice'",Integer.class).intValue());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ai_project_source_attachment",Integer.class).intValue());
        assertEquals(1, transaction(() -> projects.deleteUserProjects("alice")).intValue());
        assertTrue(projects.list("alice").isEmpty());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ai_project_storage_usage WHERE owner_user_id='alice'",Integer.class).intValue());
        assertEquals(1, projects.detail("bob", bob).sources().size());
    }

    @Test public void officeUploadKeepsExtractedTextAndCopiesTheExactHistoricalOriginal() throws Exception {
        byte[] first = word("平均准确率：82.7%");
        byte[] next = word("平均准确率：85.1%");
        var original = transaction(() -> projects.addSource("alice", project,
                new MockMultipartFile("file", "实验结果.docx", null, first)));
        transaction(() -> projects.replaceSource("alice", project, original.id(), 1,
                new MockMultipartFile("file", "实验结果.docx", null, next)));
        String previousText = projects.sourceVersion("alice", project, original.id(), 1).text();
        String currentText = projects.sourceVersion("alice", project, original.id(), 0).text();
        assertTrue(previousText.contains("平均准确率：82.7%"));
        assertTrue(currentText.contains("平均准确率：85.1%"));
        assertEquals(first.length + next.length + previousText.getBytes(StandardCharsets.UTF_8).length
                + currentText.getBytes(StandardCharsets.UTF_8).length,
                db.queryForObject("SELECT used_bytes FROM ai_project_storage_usage WHERE owner_user_id='alice'", Integer.class).intValue());

        when(chatFiles.upload(eq("alice"), any(MultipartFile.class))).thenAnswer(call -> {
            MultipartFile upload = call.getArgument(1);
            assertEquals("实验结果.docx", upload.getOriginalFilename());
            assertArrayEquals(first, upload.getBytes());
            return Map.of("attachmentId", "f_exact_original");
        });
        assertEquals(404, failure(() -> projects.copyAttachment("bob", project, original.id(), 1)));
        assertEquals("f_exact_original", projects.copyAttachment("alice", project, original.id(), 1).get("attachmentId"));
        assertEquals(1, db.queryForObject("SELECT version_no FROM ai_project_source_attachment WHERE attachment_id='f_exact_original'", Integer.class).intValue());
        transaction(() -> { projects.deleteProject("alice", project); return null; });
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ai_project_source_original", Integer.class).intValue());
        assertEquals(0, db.queryForObject("SELECT used_bytes FROM ai_project_storage_usage WHERE owner_user_id='alice'", Integer.class).intValue());
    }

    private static byte[] word(String text) throws Exception {
        try (var document = new XWPFDocument(); var bytes = new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText(text);
            document.write(bytes);
            return bytes.toByteArray();
        }
    }

    private static int failure(Runnable action) {
        return assertThrows(ResponseStatusException.class, action::run).getStatusCode().value();
    }

    private <T> T transaction(Supplier<T> action) {
        return tx.execute(status -> action.get());
    }

    private static MockMultipartFile file(String name, String text) {
        return new MockMultipartFile("file", name, "text/plain", text.getBytes(StandardCharsets.UTF_8));
    }
}
