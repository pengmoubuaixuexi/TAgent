package cn.bugstack.ai.domain.agent.service.execute.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Execution status, persisted outputs and model review are independent. Never infer intent from prose. */
public final class RunDelivery {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_RECEIPTS = 10;
    private final Set<String> versions = new HashSet<>();
    private final Map<String, Saved> latest = new LinkedHashMap<>();
    private boolean omitted, documentSinceReview, reviewedDelivery;
    private int unsaved, checked, invalid, isolated;
    private String review = "UNOBSERVED";

    private record Saved(String artifactId, int revision, String format, String title) {}
    public record Handoff(String manifest, boolean reviewedDelivery) {}

    /** Never use session history or the worker thread's MDC as a source of deliverables. */
    public static RunDelivery forOwner(String runId, String userId) {
        if (runId == null || runId.isBlank() || userId == null || userId.isBlank()) return null;
        var state = RunBudgetRegistry.find(runId);
        return state != null && userId.equals(state.ownerUserId()) ? state.delivery() : null;
    }

    public synchronized void reviewed(String verdict) {
        review = verdict;
        // A file produced by a sandbox could be an intermediate input. Never take away
        // the ability to finish a document based solely on that file or a previous round.
        reviewedDelivery = documentSinceReview && ("VERIFIED_PASS".equals(verdict) || "VERIFIED_OPTIMIZE".equals(verdict));
        documentSinceReview = false;
    }

    public synchronized Handoff handoff() {
        if (latest.isEmpty()) return new Handoff("", false);
        var manifest = JSON.createObjectNode();
        manifest.set("saved", JSON.valueToTree(latest.values()));
        if (omitted) manifest.put("omitted", true);
        if (unsaved > 0) manifest.put("unsavedAttempts", unsaved);
        return new Handoff(manifest.toString(), reviewedDelivery && unsaved == 0 && !omitted && isolated == 0);
    }

    public synchronized void observe(String tool, String response) {
        if (!"create_artifact".equals(tool) && !"run_python".equals(tool)) return;
        reviewedDelivery = false;
        try {
            JsonNode body = JSON.readTree(response);
            if (body == null || !body.isObject()) return;
            if ("create_artifact".equals(tool)) {
                if (body.has("evaluationCheck")) {
                    isolated++;
                    if (body.path("evaluationCheck").asBoolean()) checked++; else invalid++;
                } else if (body.path("ok").asBoolean()) {
                    saved(body, false);
                } else if (!"ARTIFACT_SCOPE_UNAVAILABLE".equals(body.path("error").asText())) {
                    unsaved++;
                }
            } else {
                for (JsonNode file : body.path("files")) {
                    if (file.path("saved").asBoolean()) saved(file, true);
                    else if (file.has("evaluationCheck")) {
                        isolated++;
                        if (file.path("evaluationCheck").asBoolean()) checked++; else invalid++;
                    } else if (!file.path("isolated").asBoolean()) unsaved++;
                }
                unsaved += body.path("skippedFiles").size();
            }
        } catch (Exception ignored) { /* Missing evidence is not proof of success or failure. */ }
    }

    private void saved(JsonNode receipt, boolean file) {
        String id = receipt.path("artifactId").asText("");
        int revision = receipt.path("revision").asInt();
        if (id.isBlank() || revision <= 0) return;
        versions.add(id + ":" + revision);
        String format = file ? "FILE" : receipt.path("format").asText("");
        if (id.length() > 128 || (!file && !Set.of("MARKDOWN", "CODE", "TABLE").contains(format))) {
            omitted = true;
            return;
        }
        if (!file) documentSinceReview = true;
        Saved previous = latest.get(id);
        if (previous != null && previous.revision() >= revision) return;
        String name = receipt.path(file ? "name" : "title").asText("").replaceAll("\\p{Cntrl}", " ");
        if (name.codePointCount(0, name.length()) > 96) name = name.substring(0, name.offsetByCodePoints(0, 96));
        latest.remove(id);
        latest.put(id, new Saved(id, revision, format, name));
        if (latest.size() > MAX_RECEIPTS) {
            latest.remove(latest.keySet().iterator().next());
            omitted = true;
        }
    }

    public synchronized Map<String,Object> snapshot() {
        String status = !versions.isEmpty() ? (unsaved > 0 ? "SAVED_WITH_ERRORS" : "SAVED")
                : isolated > 0 ? "EVAL_ONLY" : unsaved > 0 ? "NOT_SAVED" : "NO_RECORD";
        return Map.of("status",status, "savedVersions",versions.size(), "unsavedAttempts",unsaved,
                "checksPassed",checked, "checksFailed",invalid, "review",review);
    }
}
