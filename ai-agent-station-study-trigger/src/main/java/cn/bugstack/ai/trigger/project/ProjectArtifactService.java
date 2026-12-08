package cn.bugstack.ai.trigger.project;

import cn.bugstack.ai.trigger.workspace.WorkspaceOutcomeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

@Service
public class ProjectArtifactService {
    static final int MAX_REVISION_CHARS = 12_000;
    private static final String PROJECT_ARTIFACTS = """
            FROM ai_run_artifact a JOIN ai_run_history h ON h.run_id=a.run_id AND h.user_id=a.owner_user_id
            JOIN ai_project_session s ON s.session_id=h.session_id AND s.owner_user_id=h.user_id
            WHERE s.project_id=? AND s.owner_user_id=? AND a.format='MARKDOWN'
            """;
    public record Summary(String artifactId, String title, int revision) {}
    public record CitationRequest(int baseRevision, int paragraphIndex, String sourceId, int sourceVersion, String quote) {}
    public record Edit(int baseRevision, Integer paragraphIndex, String instruction, String citationId,
                       Integer expectedSourceVersion, String newQuote, String before, String replacement) {}
    public record Citation(String id, int paragraphIndex, String sourceId, int sourceVersion, int currentVersion,
                           String quote, String currentQuote, String status) {}
    public record Document(String artifactId, String title, int revision, List<ProjectMarkdown.Paragraph> paragraphs,
                           List<Citation> citations) {}
    public record Impact(String artifactId, String title, int revision, String id, int paragraphIndex, String sourceId,
                         int sourceVersion, int currentVersion, String quote, String currentQuote, String status) {}
    public record Preview(int baseRevision, int paragraphIndex, String before, String replacement, String citationId,
                          Integer expectedSourceVersion, String newQuote) {}
    private record Anchor(String id, int index, String sourceId, int version, String quote) {}
    private record Reference(Citation citation, String quote) {}

    private final JdbcTemplate db;
    private final ProjectSpaceService projects;
    private final WorkspaceOutcomeService outcomes;
    private final ProjectQuoteDiscovery discovery;
    private final ProjectRevisionWriter writer;
    private final ObjectMapper json;

    public ProjectArtifactService(@Qualifier("mysqlJdbcTemplate") JdbcTemplate db, ProjectSpaceService projects,
                                  WorkspaceOutcomeService outcomes, ProjectQuoteDiscovery discovery,
                                  ProjectRevisionWriter writer, ObjectMapper json) {
        this.db = db;
        this.projects = projects;
        this.outcomes = outcomes;
        this.discovery = discovery;
        this.writer = writer;
        this.json = json;
    }

    public List<Summary> list(String user, String pid) {
        projects.requireProject(user, pid);
        return db.query("SELECT a.artifact_id,a.title,a.current_revision " + PROJECT_ARTIFACTS + " ORDER BY a.updated_at DESC,a.artifact_id",
                (r,n) -> new Summary(r.getString(1), r.getString(2), r.getInt(3)), pid, user);
    }

    private Map<String,Object> owned(String user, String pid, String aid) {
        projects.requireProject(user, pid);
        if (db.queryForObject("SELECT COUNT(*) " + PROJECT_ARTIFACTS + " AND a.artifact_id=?", Integer.class, pid, user, aid) != 1)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "项目文档不存在");
        return outcomes.artifact(user, aid, 0);
    }

    @Transactional(readOnly = true)
    public Document document(String user, String pid, String aid) {
        return document(user, pid, aid, owned(user, pid, aid));
    }

    private Document document(String user, String pid, String aid, Map<String,Object> artifact) {
        return document(user, pid, aid, artifact, new HashMap<>());
    }

    private Document document(String user, String pid, String aid, Map<String,Object> artifact,
                              Map<String,ProjectSpaceService.SourceVersion> sources) {
        int revision = ((Number) artifact.get("revision")).intValue();
        String markdown = ((JsonNode) artifact.get("content")).path("markdown").asText();
        var paragraphs = ProjectMarkdown.paragraphs(markdown);
        Map<String,Anchor> active = new LinkedHashMap<>();
        Map<String,Integer> uniqueIndexes = indexUnique(paragraphs);
        // Read the last model-authored version even after a manual edit outside the project.
        // A verified citation survives only if its original block can still be located verbatim.
        var previous = db.query("""
                SELECT revision,source_run_id FROM ai_run_artifact_revision WHERE artifact_id=?
                  AND revision<=? AND source_run_id IS NOT NULL AND format='MARKDOWN' ORDER BY revision DESC LIMIT 1
                """, (r,n) -> Map.entry(r.getInt(1), r.getString(2)), aid, revision);
        if (!previous.isEmpty()) {
            var origin = previous.get(0);
            var base = origin.getKey() == revision ? paragraphs : ProjectMarkdown.paragraphs(
                    ((JsonNode) outcomes.artifact(user, aid, origin.getKey()).get("content")).path("markdown").asText());
            var baseIndexes = origin.getKey() == revision ? uniqueIndexes : indexUnique(base);
            var inferred = discovery.find(user, pid, origin.getValue(), base.stream().map(ProjectMarkdown.Paragraph::text).toList());
            inferred.forEach((index, refs) -> {
                var original = base.get(index);
                String digest = hash(original.text());
                int located = locate(digest, index, origin.getKey() == revision, baseIndexes.get(digest) >= 0, paragraphs, uniqueIndexes);
                if (located < 0) return;
                for (var ref : refs) {
                    String id = id(pid, aid, origin.getKey(), index, ref.sourceId(), ref.sourceVersion(), ref.quote());
                    active.put(id, new Anchor(id, located, ref.sourceId(), ref.sourceVersion(), ref.quote()));
                }
            });
        }
        db.query("""
                SELECT citation_id,artifact_revision,paragraph_index,paragraph_hash,source_id,source_version,quote_text,unique_block
                FROM ai_project_citation WHERE project_id=? AND artifact_id=? AND artifact_revision<=?
                """, r -> {
            String id = r.getString(1);
            active.remove(id);
            int index = locate(r.getString(4), r.getInt(3), r.getInt(2) == revision, r.getBoolean(8), paragraphs, uniqueIndexes);
            if (index >= 0) active.put(id, new Anchor(id, index, r.getString(5), r.getInt(6), r.getString(7)));
        }, pid, aid, revision);
        List<Citation> citations = new ArrayList<>();
        Set<List<Object>> seen = new HashSet<>();
        for (var anchor : active.values()) {
            if (!seen.add(List.of(anchor.index, anchor.sourceId, anchor.version, anchor.quote))) continue;
            var latest = sources.computeIfAbsent(anchor.sourceId + ":0", key -> projects.sourceVersion(user, pid, anchor.sourceId, 0));
            String now = anchor.quote;
            if (latest.version() != anchor.version) {
                var old = sources.computeIfAbsent(anchor.sourceId + ":" + anchor.version,
                        key -> projects.sourceVersion(user, pid, anchor.sourceId, anchor.version));
                now = ProjectMarkdown.currentQuote(old.text(), anchor.quote, latest.text());
            }
            String status = anchor.quote.equals(now) ? "CURRENT" : now == null ? "MISSING" : "CHANGED";
            citations.add(new Citation(anchor.id, anchor.index, anchor.sourceId, anchor.version, latest.version(), anchor.quote, now, status));
        }
        return new Document(aid, (String) artifact.get("title"), revision, paragraphs, citations);
    }

    /** Duplicate paragraphs in a newer revision do not establish which of them inherited a reference. */
    private static Map<String,Integer> indexUnique(List<ProjectMarkdown.Paragraph> paragraphs) {
        Map<String,Integer> result = new HashMap<>();
        for (var p : paragraphs) result.merge(hash(p.text()), p.index(), (a,b) -> -1);
        return result;
    }

    private static int locate(String hash, int index, boolean sameRevision, boolean uniqueAtOrigin, List<ProjectMarkdown.Paragraph> paragraphs,
                              Map<String,Integer> uniqueIndexes) {
        if (sameRevision && index >= 0 && index < paragraphs.size() && hash(paragraphs.get(index).text()).equals(hash)) return index;
        return uniqueAtOrigin ? uniqueIndexes.getOrDefault(hash, -1) : -1;
    }

    @Transactional(readOnly = true)
    public List<Impact> impacts(String user, String pid, String sourceId) {
        projects.requireProject(user, pid);
        if (sourceId != null) projects.sourceVersion(user, pid, sourceId, 0);
        List<Impact> result = new ArrayList<>();
        // Do not read every document body when a source changes. A candidate has either a stored
        // citation or an older source snapshot attached to a run that wrote one of its revisions.
        String filter = sourceId == null ? "" : " AND src.source_id=?";
        String candidates = "SELECT a.artifact_id,a.title,a.current_revision " + PROJECT_ARTIFACTS + """
                AND (EXISTS (SELECT 1 FROM ai_project_citation c JOIN ai_project_source src ON src.source_id=c.source_id
                  WHERE c.project_id=s.project_id AND c.artifact_id=a.artifact_id AND c.source_version<src.current_version
                """ + filter + """
                ) OR EXISTS (SELECT 1 FROM ai_run_artifact_revision r JOIN ai_chat_file_run f ON f.run_id=r.source_run_id
                  JOIN ai_project_source_attachment orig ON orig.attachment_id=f.attachment_id
                  JOIN ai_project_source src ON src.source_id=orig.source_id WHERE r.artifact_id=a.artifact_id
                    AND src.project_id=s.project_id AND orig.version_no<src.current_version
                """ + filter + ")) ORDER BY a.updated_at DESC,a.artifact_id";
        Object[] params = sourceId == null ? new Object[]{pid,user} : new Object[]{pid,user,sourceId,sourceId};
        var affected = db.query(candidates, (r,n) -> new Summary(r.getString(1),r.getString(2),r.getInt(3)), params);
        Map<String,ProjectSpaceService.SourceVersion> sources = new HashMap<>();
        for (var summary : affected) {
            var artifact = document(user, pid, summary.artifactId, outcomes.artifact(user, summary.artifactId, summary.revision), sources);
            for (var c : artifact.citations) {
                if (!c.status.equals("CURRENT") && (sourceId == null || sourceId.equals(c.sourceId)))
                    result.add(new Impact(artifact.artifactId, artifact.title, artifact.revision, c.id, c.paragraphIndex,
                            c.sourceId, c.sourceVersion, c.currentVersion, c.quote, c.currentQuote, c.status));
            }
        }
        return result;
    }

    @Transactional
    public Document bind(String user, String pid, String aid, CitationRequest request) {
        projects.lockProject(user, pid);
        var artifact = owned(user, pid, aid);
        int revision = ((Number) artifact.get("revision")).intValue();
        checkRevision(request.baseRevision, revision);
        // Serialize custom bindings with all other artifact edits, including the ordinary outcomes editor.
        int locked = db.queryForObject("SELECT current_revision FROM ai_run_artifact WHERE artifact_id=? AND owner_user_id=? FOR UPDATE",
                Integer.class, aid, user);
        checkRevision(request.baseRevision, locked);
        var blocks = ProjectMarkdown.paragraphs(((JsonNode) artifact.get("content")).path("markdown").asText());
        var paragraph = selected(blocks, request.paragraphIndex);
        if (request.sourceVersion < 1 || request.sourceId == null) throw bad("请选择引文所属的资料版本");
        var source = projects.sourceVersion(user, pid, request.sourceId, request.sourceVersion);
        String quote = verified(source.text(), request.quote);
        String id = id(pid, aid, revision, paragraph.index(), source.sourceId(), source.version(), quote);
        int count = db.queryForObject("SELECT COUNT(*) FROM ai_project_citation WHERE project_id=? AND artifact_id=? AND citation_id<>?",
                Integer.class, pid, aid, id);
        if (count >= 500) throw bad("每份文档最多可以保留 500 条手动引用");
        store(pid, aid, revision, paragraph, indexUnique(blocks), id, source.sourceId(), source.version(), quote);
        return document(user, pid, aid, artifact);
    }

    private void store(String pid, String aid, int revision, ProjectMarkdown.Paragraph paragraph, Map<String,Integer> indexes, String id,
                       String sourceId, int version, String quote) {
        String digest = hash(paragraph.text());
        boolean unique = indexes.get(digest) >= 0;
        db.update("""
                INSERT INTO ai_project_citation(citation_id,project_id,artifact_id,artifact_revision,paragraph_index,
                    paragraph_hash,source_id,source_version,quote_text,unique_block) VALUES(?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE artifact_revision=?,paragraph_index=?,paragraph_hash=?,source_version=?,quote_text=?,unique_block=?
                """, id, pid, aid, revision, paragraph.index(), digest, sourceId, version, quote, unique,
                revision, paragraph.index(), digest, version, quote, unique);
    }

    public Preview preview(String user, String pid, String aid, Edit edit) {
        var data = owned(user, pid, aid);
        var artifact = document(user, pid, aid, data);
        checkRevision(edit.baseRevision, artifact.revision);
        var paragraph = selected(artifact.paragraphs, edit.paragraphIndex);
        var ref = reference(user, pid, artifact, paragraph, edit);
        String instruction = edit.instruction == null ? "" : edit.instruction.strip();
        if (instruction.isEmpty() && ref != null) instruction = "根据新版资料更新这一段中的相关事实。";
        if (instruction.isEmpty() || instruction.length() > 2000) throw bad("修订要求需为 1–2000 个字符");
        if (paragraph.text().length() > MAX_REVISION_CHARS) throw bad("该段超过 12000 个字符，无法生成局部修订预览");
        String replacement = writer.draft(user, paragraph.text(), instruction, ref == null ? null : ref.citation.quote,
                ref == null ? null : ref.quote);
        if (replacement == null || replacement.isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型没有返回修订正文");
        checkReplacement(replacement);
        if (replacement.equals(paragraph.text())) throw bad("修订没有改变所选段落");
        var original = ((JsonNode) data.get("content")).path("markdown").asText();
        checkBoundaries(artifact, paragraph, replacement, ProjectMarkdown.replace(original, paragraph, replacement));
        return new Preview(artifact.revision, paragraph.index(), paragraph.text(), replacement,
                ref == null ? null : ref.citation.id, ref == null ? null : ref.citation.currentVersion, ref == null ? null : ref.quote);
    }

    @Transactional
    public Document apply(String user, String pid, String aid, Edit edit) {
        projects.lockProject(user, pid);
        var data = owned(user, pid, aid);
        var artifact = document(user, pid, aid, data);
        checkRevision(edit.baseRevision, artifact.revision);
        var paragraph = selected(artifact.paragraphs, edit.paragraphIndex);
        if (!paragraph.text().equals(edit.before)) throw conflict("选中段落已改变，请重新预览");
        checkReplacement(edit.replacement);
        var ref = reference(user, pid, artifact, paragraph, edit);
        if (paragraph.text().equals(edit.replacement)) throw bad("修订没有改变所选段落");
        String body = ((JsonNode) data.get("content")).path("markdown").asText();
        String updated = ProjectMarkdown.replace(body, paragraph, edit.replacement);
        var blocks = checkBoundaries(artifact, paragraph, edit.replacement, updated);
        var request = json.createObjectNode().put("revision", artifact.revision).put("format", "MARKDOWN").put("title", artifact.title);
        request.putObject("content").put("markdown", updated);
        var saved = outcomes.save(user, aid, request);
        int next = ((Number) saved.get("revision")).intValue();
        var indexes = indexUnique(blocks);
        for (var c : artifact.citations) {
            boolean isSelected = c.paragraphIndex == paragraph.index();
            boolean updatedReference = isSelected && ref != null && ref.citation.id.equals(c.id);
            // A rewritten paragraph can no longer silently assert other prior citations.
            if (isSelected && !updatedReference && !ProjectMarkdown.uniqueQuote(edit.replacement, c.quote)) continue;
            store(pid, aid, next, blocks.get(c.paragraphIndex), indexes, c.id, c.sourceId,
                    updatedReference ? c.currentVersion : c.sourceVersion, updatedReference ? ref.quote : c.quote);
        }
        return document(user, pid, aid, saved);
    }

    private Reference reference(String user, String pid, Document document, ProjectMarkdown.Paragraph paragraph, Edit edit) {
        if (edit.citationId == null || edit.citationId.isBlank()) {
            if (edit.expectedSourceVersion != null || edit.newQuote != null) throw bad("请选择要核对的引用");
            return null;
        }
        var citation = document.citations.stream().filter(c -> c.id.equals(edit.citationId) && c.paragraphIndex == paragraph.index())
                .findFirst().orElseThrow(() -> conflict("该段落的引用已改变，请刷新"));
        if (!Objects.equals(edit.expectedSourceVersion, citation.currentVersion)) throw conflict("资料已有新版本，请重新预览");
        String quote = edit.newQuote != null && !edit.newQuote.isBlank() ? edit.newQuote : citation.currentQuote;
        if (quote == null) throw bad("无法自动定位新版引文，请从当前资料中选择一段确切原文");
        var source = projects.sourceVersion(user, pid, citation.sourceId, citation.currentVersion);
        return new Reference(citation, verified(source.text(), quote));
    }

    private static String verified(String text, String quote) {
        if (quote == null || quote.length() > 2000 || !ProjectMarkdown.uniqueQuote(text, quote))
            throw bad("引文必须是资料中唯一出现的原文，长度不可超过 2000 字符");
        return quote;
    }

    private static ProjectMarkdown.Paragraph selected(List<ProjectMarkdown.Paragraph> paragraphs, Integer index) {
        if (index == null || index < 0 || index >= paragraphs.size()) throw bad("请选择文档中的一个有效段落");
        return paragraphs.get(index);
    }

    private static void checkReplacement(String replacement) {
        if (replacement != null && replacement.length() > MAX_REVISION_CHARS)
            throw bad("修订后的段落超过 12000 字符，请在修改要求中限制成稿长度");
        if (replacement == null || replacement.isBlank() || ProjectMarkdown.paragraphs(replacement).size() != 1)
            throw bad("修订稿需保持为一个非空 Markdown 段落");
    }

    private static List<ProjectMarkdown.Paragraph> checkBoundaries(Document document, ProjectMarkdown.Paragraph paragraph,
                                                                  String replacement, String updated) {
        var blocks = ProjectMarkdown.paragraphs(updated);
        if (blocks.size() != document.paragraphs.size() || !blocks.get(paragraph.index()).text().equals(replacement))
            throw bad("修订稿改变了文档的 Markdown 段落边界，请调整修改要求");
        return blocks;
    }

    private static void checkRevision(int expected, int current) {
        if (expected != current) throw conflict("文档已有新版本，请刷新后重新预览");
    }

    private static ResponseStatusException bad(String reason) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason); }
    private static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT, reason); }
    private static String id(String pid, String aid, int revision, int index, String source, int version, String quote) {
        return hash(String.join("\0", pid, aid, String.valueOf(revision), String.valueOf(index), source, String.valueOf(version), quote));
    }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
