package cn.bugstack.ai.trigger.project;

import cn.bugstack.ai.infrastructure.adapter.repository.attachment.ChatFileParser;
import cn.bugstack.ai.infrastructure.adapter.repository.attachment.ChatFileService;
import cn.bugstack.ai.infrastructure.adapter.repository.attachment.ChatFileType;
import cn.bugstack.ai.trigger.security.ConversationAccess;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class ProjectSpaceService {
    public static final int MAX_SOURCE_BYTES = 512 * 1024;
    private static final int MAX_PARSED_FILE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_EXTRACTED_TEXT_BYTES = 1024 * 1024;
    private static final Set<String> CANONICAL_TEXT_EXTENSIONS = Set.of("txt", "md", "csv", "tsv");
    private final JdbcTemplate db;
    private final ConversationAccess conversations;
    private final ChatFileService files;
    private final ChatFileParser parser;
    @Value("${agent.projects.max-source-bytes-per-user:67108864}")
    private long maxBytesPerUser = 64L * 1024 * 1024;

    public ProjectSpaceService(@Qualifier("mysqlJdbcTemplate") JdbcTemplate db, ConversationAccess conversations,
                               ChatFileService files, ChatFileParser parser) {
        this.db = db;
        this.conversations = conversations;
        this.files = files;
        this.parser = parser;
    }

    public record Project(String id, String name) {}
    public record Session(String sessionId) {}
    public record Source(String id, String name, int version) {}
    public record SourceVersion(String sourceId, int version, String name, String text) {}
    public record Detail(String id, String name, List<Session> sessions, List<Source> sources) {}
    private record SourceUpload(String name, String text, byte[] original) {}

    public List<Project> list(String user) {
        return db.query("""
                SELECT project_id,name FROM ai_project_space WHERE owner_user_id=?
                ORDER BY created_at DESC,project_id
                """, (row, n) -> new Project(row.getString(1), row.getString(2)), user);
    }

    public Project create(String user, String name) {
        name = name == null ? "" : name.strip();
        if (name.isEmpty() || name.length() > 128 || name.chars().anyMatch(Character::isISOControl)) {
            throw bad("项目名称须为 1 到 128 个字符");
        }
        String id = "p_" + UUID.randomUUID();
        db.update("INSERT INTO ai_project_space(project_id,owner_user_id,name) VALUES(?,?,?)", id, user, name);
        return new Project(id, name);
    }

    @Transactional
    public void deleteProject(String user, String projectId) {
        lockProject(user, projectId);
        Long bytes = db.queryForObject("""
                SELECT COALESCE(SUM(OCTET_LENGTH(v.body_text) + COALESCE(OCTET_LENGTH(o.original_bytes),0)),0)
                FROM ai_project_source_version v JOIN ai_project_source s ON s.source_id=v.source_id
                LEFT JOIN ai_project_source_original o ON o.source_id=v.source_id AND o.version_no=v.version_no
                WHERE s.project_id=?
                """, Long.class, projectId);
        if (bytes != null && bytes > 0 && db.update("""
                UPDATE ai_project_storage_usage SET used_bytes=used_bytes-?
                WHERE owner_user_id=? AND used_bytes>=?
                """, bytes, user, bytes) != 1) {
            throw new IllegalStateException("资料存储记录不一致");
        }
        db.update("DELETE FROM ai_project_space WHERE project_id=? AND owner_user_id=?", projectId, user);
    }

    /** Remove the account's private sources and project memberships. Chat and artifact services own their records. */
    @Transactional
    public int deleteUserProjects(String user) {
        int deleted = db.update("DELETE FROM ai_project_space WHERE owner_user_id=?", user);
        db.update("DELETE FROM ai_project_storage_usage WHERE owner_user_id=?", user);
        return deleted;
    }

    public Project requireProject(String user, String projectId) {
        return ownedProject(user, projectId, false);
    }

    /** Serialize changes to this project's mutable head pointers within the caller's transaction. */
    public Project lockProject(String user, String projectId) {
        return ownedProject(user, projectId, true);
    }

    private Project ownedProject(String user, String projectId, boolean lock) {
        String sql = "SELECT project_id,name FROM ai_project_space WHERE project_id=? AND owner_user_id=?";
        return db.query(lock ? sql + " FOR UPDATE" : sql,
                        (row, n) -> new Project(row.getString(1), row.getString(2)), projectId, user)
                .stream().findFirst().orElseThrow(() -> missing("项目不存在"));
    }

    @Transactional(readOnly = true)
    public Detail detail(String user, String projectId) {
        Project project = requireProject(user, projectId);
        List<Session> sessions = db.query("""
                SELECT session_id FROM ai_project_session WHERE project_id=? AND owner_user_id=?
                ORDER BY created_at DESC,session_id
                """, (row, n) -> new Session(row.getString(1)), projectId, user);
        List<Source> sources = db.query("""
                SELECT source_id,name,current_version FROM ai_project_source WHERE project_id=?
                ORDER BY created_at DESC,source_id
                """, (row, n) -> new Source(row.getString(1), row.getString(2), row.getInt(3)), projectId);
        return new Detail(project.id(), project.name(), sessions, sources);
    }

    public Project forSession(String user, String rawId) {
        String session = sessionId(user, rawId);
        return db.query("""
                SELECT p.project_id,p.name FROM ai_project_session s JOIN ai_project_space p
                  ON p.project_id=s.project_id AND p.owner_user_id=s.owner_user_id
                WHERE s.owner_user_id=? AND s.session_id=?
                """, (row, n) -> new Project(row.getString(1), row.getString(2)), user, session)
                .stream().findFirst().orElse(null);
    }

    public int detachSession(String user, String rawId) {
        return db.update("DELETE FROM ai_project_session WHERE owner_user_id=? AND session_id=?", user, sessionId(user, rawId));
    }

    @Transactional
    public Session attachSession(String user, String projectId, String rawId) {
        lockProject(user, projectId);
        boolean create = rawId == null;
        String session = create ? "session_" + UUID.randomUUID() : sessionId(user, rawId);
        conversations.session(session, user, create);
        Project previous = forSession(user, session);
        if (previous != null && !projectId.equals(previous.id())) throw sessionConflict();
        if (previous == null) {
            try {
                db.update("INSERT INTO ai_project_session(project_id,owner_user_id,session_id) VALUES(?,?,?)",
                        projectId, user, session);
            } catch (DuplicateKeyException race) {
                throw sessionConflict();
            }
        }
        return new Session(session);
    }

    private static ResponseStatusException sessionConflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "这个会话已关联其他项目");
    }

    private static String sessionId(String user, String raw) {
        String id = raw == null ? "" : raw.strip();
        for (String prefix : List.of("default:" + user + ":", user + ":")) {
            if (id.startsWith(prefix)) {
                id = id.substring(prefix.length());
                break;
            }
        }
        if (id.isBlank() || id.length() > 255 || id.contains(":") || id.chars().anyMatch(Character::isISOControl)) {
            throw bad("无效的会话标识");
        }
        return id;
    }

    @Transactional
    public Source addSource(String user, String projectId, MultipartFile file) {
        requireProject(user, projectId);
        SourceUpload upload = readUpload(file);
        lockProject(user, projectId);
        String id = "ps_" + UUID.randomUUID();
        db.update("INSERT INTO ai_project_source(source_id,project_id,name,current_version) VALUES(?,?,?,1)",
                id, projectId, upload.name());
        return saveVersion(user, id, 1, upload);
    }

    @Transactional
    public Source replaceSource(String user, String projectId, String sourceId, int expected, MultipartFile file) {
        if (expected < 1 || expected == Integer.MAX_VALUE) throw bad("请选择有效的资料版本");
        SourceVersion current = sourceVersion(user, projectId, sourceId, 0);
        if (current.version() != expected) throw versionConflict();
        SourceUpload upload = readUpload(file);
        lockProject(user, projectId);
        int next = expected + 1;
        int changed = db.update("""
                UPDATE ai_project_source SET current_version=?,name=?
                WHERE project_id=? AND source_id=? AND current_version=?
                """, next, upload.name(), projectId, sourceId, expected);
        if (changed == 0) throw versionConflict();
        return saveVersion(user, sourceId, next, upload);
    }

    private static ResponseStatusException versionConflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "资料已更新，请刷新后再上传");
    }

    private Source saveVersion(String user, String sourceId, int version, SourceUpload upload) {
        // Conditional increment is atomic even for simultaneous uploads into different projects.
        long bytes = upload.text().getBytes(StandardCharsets.UTF_8).length
                + (upload.original() == null ? 0L : upload.original().length);
        db.update("""
                INSERT INTO ai_project_storage_usage(owner_user_id) VALUES (?)
                ON DUPLICATE KEY UPDATE owner_user_id=owner_user_id
                """, user);
        int reserved = db.update("""
                UPDATE ai_project_storage_usage SET used_bytes=used_bytes+?
                WHERE owner_user_id=? AND used_bytes<=?
                """, bytes, user, Math.max(0L, maxBytesPerUser) - bytes);
        if (reserved != 1) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "项目资料总量已达到当前账户的存储上限");
        db.update("INSERT INTO ai_project_source_version(source_id,version_no,name,body_text) VALUES(?,?,?,?)",
                sourceId, version, upload.name(), upload.text());
        if (upload.original() != null) {
            db.update("INSERT INTO ai_project_source_original(source_id,version_no,original_bytes) VALUES(?,?,?)",
                    sourceId, version, upload.original());
        }
        return new Source(sourceId, upload.name(), version);
    }

    public List<Source> versions(String user, String projectId, String sourceId) {
        List<Source> result = db.query("""
                SELECT v.source_id,v.name,v.version_no FROM ai_project_source_version v
                JOIN ai_project_source s ON s.source_id=v.source_id JOIN ai_project_space p ON p.project_id=s.project_id
                WHERE p.owner_user_id=? AND p.project_id=? AND v.source_id=? ORDER BY v.version_no DESC
                """, (row, n) -> new Source(row.getString(1), row.getString(2), row.getInt(3)),
                user, projectId, sourceId);
        if (result.isEmpty()) throw missing("资料不存在");
        return result;
    }

    /** A zero version requests the current snapshot. All other reads are immutable and explicitly scoped. */
    public SourceVersion sourceVersion(String user, String projectId, String sourceId, int version) {
        if (version < 0) throw bad("无效的资料版本");
        return db.query("""
                SELECT v.source_id,v.version_no,v.name,v.body_text FROM ai_project_source_version v
                JOIN ai_project_source s ON s.source_id=v.source_id JOIN ai_project_space p ON p.project_id=s.project_id
                WHERE p.owner_user_id=? AND p.project_id=? AND v.source_id=?
                  AND v.version_no=CASE WHEN ?=0 THEN s.current_version ELSE ? END
                """, (row, n) -> new SourceVersion(row.getString(1), row.getInt(2), row.getString(3), row.getString(4)),
                user, projectId, sourceId, version, version).stream().findFirst()
                .orElseThrow(() -> missing("资料或版本不存在"));
    }

    public Map<String,Object> copyAttachment(String user, String projectId, String sourceId, int version) {
        SourceVersion snapshot = sourceVersion(user, projectId, sourceId, version);
        var original = db.query("SELECT original_bytes FROM ai_project_source_original WHERE source_id=? AND version_no=?",
                (row, n) -> row.getBytes(1), sourceId, snapshot.version());
        byte[] content = original.isEmpty() ? snapshot.text().getBytes(StandardCharsets.UTF_8) : original.get(0);
        Map<String,Object> result = files.upload(user, new SnapshotFile(snapshot.name(), content));
        String attachmentId = (String) result.get("attachmentId");
        try {
            db.update("INSERT INTO ai_project_source_attachment(attachment_id,source_id,version_no) VALUES(?,?,?)",
                    attachmentId, sourceId, snapshot.version());
        } catch (RuntimeException failure) {
            files.deletePending(user, attachmentId);
            throw failure;
        }
        return result;
    }

    private SourceUpload readUpload(MultipartFile file) {
        if (file == null || file.isEmpty()) throw bad("请选择非空资料");
        String name = file.getOriginalFilename();
        if (name == null || name.isBlank() || name.length() > 255 || name.contains("/") || name.contains("\\")
                || name.chars().anyMatch(Character::isISOControl)) throw bad("无效的文件名");
        ChatFileType type = ChatFileType.of(name);
        if (type == null) throw bad("请上传文本、代码、PDF、Word、Excel 或 PPT 资料");
        boolean canonicalText = CANONICAL_TEXT_EXTENSIONS.contains(type.extension());
        int limit = canonicalText ? MAX_SOURCE_BYTES : MAX_PARSED_FILE_BYTES;
        String sizeMessage = canonicalText ? "TXT、MD、CSV 和 TSV 单份最多 512 KiB" : "单份资料最多 8 MiB";
        if (file.getSize() > limit) throw tooLarge(sizeMessage);
        try (InputStream in = file.getInputStream()) {
            byte[] bytes = in.readNBytes(limit + 1);
            if (bytes.length > limit) throw tooLarge(sizeMessage);
            if (bytes.length == 0) throw bad("请选择非空资料");
            if (!canonicalText) return parseUpload(name, type, bytes);
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            text = text.replace("\r\n", "\n").replace('\r', '\n');
            if (text.isBlank() || text.indexOf('\0') >= 0) throw bad("请上传包含文本内容的资料");
            return new SourceUpload(name, text, null);
        } catch (CharacterCodingException e) {
            throw bad("请将资料保存为 UTF-8 编码后上传");
        } catch (IOException e) {
            throw bad("读取上传资料失败");
        }
    }

    private SourceUpload parseUpload(String name, ChatFileType type, byte[] bytes) throws IOException {
        // Keep user-selected file names out of the temporary filesystem path.
        Path work = Files.createTempFile("tagent-project-source-", ".upload");
        try {
            Files.write(work, bytes);
            var extracted = parser.extractSourceText(work, type, MAX_EXTRACTED_TEXT_BYTES);
            if (extracted.exceeded() || extracted.text().getBytes(StandardCharsets.UTF_8).length > MAX_EXTRACTED_TEXT_BYTES) {
                throw tooLarge("提取后的资料文本超过 1 MiB，请拆成多份资料后上传");
            }
            return new SourceUpload(name, extracted.text(), bytes);
        } catch (ChatFileParser.ParseFailure failure) {
            throw bad(failure.getMessage());
        } finally {
            Files.deleteIfExists(work);
        }
    }

    private record SnapshotFile(String filename, byte[] bytes) implements MultipartFile {
        @Override public String getName() { return "file"; }
        @Override public String getOriginalFilename() { return filename; }
        @Override public String getContentType() { return "application/octet-stream"; }
        @Override public boolean isEmpty() { return bytes.length == 0; }
        @Override public long getSize() { return bytes.length; }
        @Override public byte[] getBytes() { return bytes.clone(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(bytes); }
        @Override public void transferTo(File dest) throws IOException { Files.write(dest.toPath(), bytes); }
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException missing(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }

    private static ResponseStatusException tooLarge(String message) {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, message);
    }
}
