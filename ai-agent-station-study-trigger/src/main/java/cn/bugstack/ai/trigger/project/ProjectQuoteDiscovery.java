package cn.bugstack.ai.trigger.project;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Match verbatim evidence only against the project snapshots actually attached to the producing run. */
@Service
public class ProjectQuoteDiscovery {
    public record VerifiedQuote(String sourceId, int sourceVersion, String quote) {}
    record Snapshot(String sourceId, int version, String text) {}
    private static final Pattern QUOTED = Pattern.compile(
            "“([^”\\r\\n]{4,2000})”|「([^」\\r\\n]{4,2000})」|\"([^\"\\r\\n]{4,2000})\"");
    private final JdbcTemplate db;

    public ProjectQuoteDiscovery(@Qualifier("mysqlJdbcTemplate") JdbcTemplate db) {
        this.db = db;
    }

    public Map<Integer,List<VerifiedQuote>> find(String user, String projectId, String runId, List<String> paragraphs) {
        if (runId == null || paragraphs.isEmpty()) return Map.of();
        var snapshots = db.query("""
                SELECT v.source_id,v.version_no,v.body_text FROM ai_project_source_version v
                JOIN ai_project_source src ON src.source_id=v.source_id
                WHERE src.project_id=? AND EXISTS (
                    SELECT 1 FROM ai_project_source_attachment orig
                    JOIN ai_chat_file_run f ON f.attachment_id=orig.attachment_id
                    JOIN ai_run_history h ON h.run_id=f.run_id
                    JOIN ai_project_session s ON s.session_id=h.session_id AND s.owner_user_id=h.user_id
                    WHERE orig.source_id=v.source_id AND orig.version_no=v.version_no
                      AND s.project_id=src.project_id AND h.run_id=? AND h.user_id=?)
                """, (r, n) -> new Snapshot(r.getString(1), r.getInt(2), r.getString(3)), projectId, runId, user);
        return match(snapshots, paragraphs);
    }

    static Map<Integer,List<VerifiedQuote>> match(List<Snapshot> snapshots, List<String> paragraphs) {
        if (snapshots.isEmpty()) return Map.of();
        Map<String,Set<Integer>> wholeLines = new LinkedHashMap<>();
        Map<String,Set<Integer>> excerpts = new LinkedHashMap<>();
        for (int index = 0; index < paragraphs.size(); index++) {
            String paragraph = paragraphs.get(index);
            for (String raw : paragraph.lines().toList()) {
                String line = raw.strip();
                if (line.startsWith(">")) add(excerpts, line.substring(1).strip(), index);
                else add(wholeLines, line, index);
            }
            var quoted = QUOTED.matcher(paragraph);
            while (quoted.find()) {
                for (int group = 1; group <= quoted.groupCount(); group++) {
                    if (quoted.group(group) != null) add(excerpts, quoted.group(group), index);
                }
            }
        }
        // Unquoted material must match a whole source row. Short numbers or shared boilerplate
        // alone cannot identify a source. User-selected citations support smaller excerpts.
        Map<String,Set<Integer>> candidates = new LinkedHashMap<>(excerpts);
        for (var source : snapshots) {
            source.text.lines().map(String::strip).filter(wholeLines::containsKey).forEach(line ->
                    candidates.computeIfAbsent(line, ignored -> new LinkedHashSet<>()).addAll(wholeLines.get(line)));
        }
        Map<Integer,List<VerifiedQuote>> result = new HashMap<>();
        for (var candidate : candidates.entrySet()) {
            String quote = candidate.getKey();
            Snapshot origin = null;
            for (var source : snapshots) {
                int first = source.text.indexOf(quote);
                if (first < 0) continue;
                if (origin != null || source.text.indexOf(quote, first + 1) >= 0) {
                    origin = null;
                    break;
                }
                origin = source;
            }
            if (origin == null) continue;
            var ref = new VerifiedQuote(origin.sourceId, origin.version, quote);
            for (int index : candidate.getValue()) result.computeIfAbsent(index, ignored -> new ArrayList<>()).add(ref);
        }
        return result;
    }

    private static void add(Map<String,Set<Integer>> candidates, String value, int index) {
        if (value.length() >= 4 && value.length() <= 2000 && value.codePoints().anyMatch(Character::isLetter)) {
            candidates.computeIfAbsent(value, ignored -> new LinkedHashSet<>()).add(index);
        }
    }
}
