package cn.bugstack.ai.domain.agent.service.execute.common;

import cn.bugstack.ai.domain.agent.service.execute.snapshot.FlowOutputRef;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * One instance per consumer attempt. Only the scheduler can add inputs. The model receives
 * opaque handles and bounded previews. A saved version has a stable name within the run,
 * but only a lookup in this consumer's inputs grants access. Tool receipts are collected separately from
 * readable inputs so parallel siblings and a retry cannot acquire one another's capabilities.
 */
public final class FlowStepOutputs {
    public static final String KEY = "agent.flow.outputs";
    public static final String NAME = "inspect_step_output";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_SAVED = 10, MAX_SUPPORTING = 2, MAX_HINTS = 6;
    private static final String MISSING = "{\"ok\":false,\"error\":\"OUTPUT_NOT_AVAILABLE\",\"message\":\"引用不属于当前依赖、已失效或不能读取正文\"}";
    private static final String INVALID = "{\"ok\":false,\"error\":\"INVALID_ARGUMENTS\"}";
    public static final ToolDefinition READ = ToolDefinition.builder().name(NAME)
            .description("按需分页读取上游正文、代码、表格或工具证据。仅用本步骤清单的 outputId，不接受路径或产物 ID。按 nextOffset 继续。")
            .inputSchema("""
                    {"type":"object","additionalProperties":false,"required":["outputId"],"properties":{
                    "outputId":{"type":"string"},"offset":{"type":"integer","minimum":0},
                    "limit":{"type":"integer","minimum":1,"maximum":4000},
                    "jsonPointer":{"type":"string","description":"仅工具证据使用"}}}
                    """).build();

    private final String user, run;
    private final String nonce = UUID.randomUUID().toString().substring(0, 12);
    private final Map<String, Input> inputs = new LinkedHashMap<>();
    private final Map<String, FlowOutputRef> saved = new LinkedHashMap<>();
    private final Map<String, FlowOutputRef> evidence = new LinkedHashMap<>();
    // Only handles, not bodies. Keep current-step reads valid even when preview candidates are evicted.
    private final Set<String> currentEvidence = new HashSet<>();
    private record Input(int step, String kind, String text, FlowOutputRef ref) {}

    public FlowStepOutputs(String user, String run) {
        this.user = user;
        this.run = run;
    }

    public static FlowStepOutputs from(Map<String, Object> scope) {
        if (scope == null || !(scope.get(KEY) instanceof FlowStepOutputs view)) return null;
        return view.user != null && !view.user.isBlank() && view.user.equals(scope.get("userId"))
                && view.run != null && !view.run.isBlank() && view.run.equals(scope.get("agent.run_id")) ? view : null;
    }

    public boolean hasInputs() { return !inputs.isEmpty(); }
    public boolean hasArtifacts() { return inputs.values().stream().anyMatch(i -> i.ref != null && i.ref.getArtifactId() != null); }

    public FlowOutputRef artifact(String handle) {
        Input input = inputs.get(handle);
        return input == null || input.ref == null || input.ref.getArtifactId() == null ? null : input.ref;
    }

    // No global index or snapshot schema change. The tuple excludes consumer, dependency order
    // and display metadata, so a restored receipt resolves to the same ID in the same run.
    private String artifactHandle(FlowOutputRef ref) {
        String tuple = JSON.createArrayNode().add(user).add(run).add(ref.getArtifactId()).add(ref.getRevision()).toString();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(tuple.getBytes(StandardCharsets.UTF_8));
            return "a_" + HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Prefer versions the step actually saved. Referenced evidence wins over incidental search hits. */
    public synchronized List<FlowOutputRef> finish(String answer) {
        List<FlowOutputRef> result = new ArrayList<>(saved.values());
        List<FlowOutputRef> candidates = new ArrayList<>(evidence.values());
        Collections.reverse(candidates);
        List<FlowOutputRef> adopted = candidates.stream().filter(r -> answer.contains(r.getResultRef())).toList();
        (adopted.isEmpty() ? candidates : adopted).stream().limit(MAX_SUPPORTING).forEach(result::add);
        return List.copyOf(result);
    }

    public synchronized boolean permitsEvidence(String reference) {
        if (reference == null || reference.isBlank()) return false;
        if (currentEvidence.contains(reference)) return true;
        return inputs.values().stream().anyMatch(i -> i.ref != null && reference.equals(i.ref.getResultRef()));
    }

    public synchronized void rememberEvidence(String tool, ToolResultReferenceService.StoredResult receipt, String projected) {
        if (receipt == null || !receipt.stored() || projected == null) return;
        String preview = projected;
        String type = receipt.outputType() != null && receipt.outputType().startsWith("json") ? "JSON" : "EVIDENCE";
        try {
            if (projected.contains(receipt.resultRef())) {
                JsonNode summary = JSON.readTree(projected).path("summary");
                if (!summary.isMissingNode()) preview = summary.isTextual() ? summary.asText() : summary.toString();
            }
        } catch (Exception ignored) { /* A non-JSON tool result remains plain data. */ }
        currentEvidence.add(receipt.resultRef());
        evidence.put(receipt.resultRef(), new FlowOutputRef(type, prefix(tool, 96), null, 0,
                null, receipt.resultRef(), prefix(preview, 220)));
        if (evidence.size() > 32) evidence.remove(evidence.keySet().iterator().next());
    }

    public synchronized void rememberSaved(String tool, String response) {
        try {
            JsonNode body = JSON.readTree(response);
            if ("create_artifact".equals(tool) && body.path("ok").asBoolean()) {
                addReceipt(body, body.path("format").asText(), body.path("filename").asText(body.path("title").asText()));
            } else if ("run_python".equals(tool) && body.path("ok").asBoolean()) {
                for (JsonNode file : body.path("files")) {
                    if (!file.path("saved").asBoolean()) continue;
                    String name = file.path("name").asText();
                    addReceipt(file, name.matches("(?i).*\\.(png|jpg|jpeg|gif|webp|svg)") ? "IMAGE" : "FILE", name);
                }
            }
        } catch (Exception ignored) { /* No valid server receipt, no reference. */ }
    }

    private void addReceipt(JsonNode item, String kind, String name) {
        String id = item.path("artifactId").asText("");
        int revision = item.path("revision").asInt();
        if (id.isBlank() || revision <= 0 || !Set.of("CODE","MARKDOWN","TABLE","FILE","IMAGE").contains(kind)) return;
        saved.remove(id);
        saved.put(id, new FlowOutputRef(kind, prefix(name, 128), id, revision,
                prefix(item.path("language").asText(""), 40), null, null));
        if (saved.size() > MAX_SAVED) saved.remove(saved.keySet().iterator().next());
    }

    /** Allocate a fair share per dependency. Never cut an identifier or half an emoji. */
    public String render(int step, String text, List<FlowOutputRef> refs, int budget) {
        return render(step, text, refs, budget, null);
    }

    public String render(int step, String text, List<FlowOutputRef> refs, int budget, String summary) {
        String base = "s" + step + "_" + nonce + "_";
        StringBuilder out = new StringBuilder();
        String id = base + "0";
        String kind = text.length() <= 262144 && ToolCallProgressEmitter.detectOutputType(text).startsWith("json") ? "JSON" : "TEXT";
        inputs.put(id, new Input(step, kind, text, null));
        out.append(kind).append(" outputId=").append(id).append(" chars=").append(text.length()).append('\n');
        int n = 0;
        if (refs != null) for (FlowOutputRef ref : refs) {
            if (ref == null) continue;
            String key = ref.getArtifactId() == null ? base + (++n) : artifactHandle(ref);
            ObjectNode row = JSON.createObjectNode().put("outputId", key).put("type", ref.getKind()).put("name", ref.getName());
            if (ref.getArtifactId() != null) {
                row.put("revision", ref.getRevision());
                if ("CODE".equals(ref.getKind())) row.put("language", ref.getLanguage());
            } else if (ref.getResultRef() != null) {
                row.put("supportingOnly", true).put("preview", ref.getPreview());
            } else continue;
            String line = row + "\n";
            if (out.length() + line.length() + 140 > budget) {
                out.append("其余引用未展示\n");
                break;
            }
            inputs.put(key, new Input(step, ref.getKind(), null, ref));
            out.append(line);
        }
        if (summary != null && !summary.isBlank() && !text.startsWith(summary) && budget - out.length() > 300)
            out.append("结果描述: ").append(prefix(summary, Math.min(240, budget - out.length() - 200))).append('\n');
        int room = Math.max(0, budget - out.length() - 65);
        out.append(prefix(text, room));
        if (room < text.length()) out.append("\n[仅预览，按需用 inspect_step_output 读取后续内容]");
        return out.toString();
    }

    public enum ReferenceUse { INSPECT, CODE, INPUT }

    /** Suggest only handles already advertised to this consumer. Never resolve an unknown ID
     * globally, substitute a different revision or echo an untrusted argument. */
    public String referenceError(ReferenceUse use, String rejected, String reason) {
        String error = switch (use) {
            case INSPECT -> "OUTPUT_NOT_AVAILABLE";
            case CODE -> "INVALID_CODE_REF";
            case INPUT -> "INVALID_INPUT_FILE";
        };
        return withHints(JSON.createObjectNode().put("ok", false).put("error", error).put("message", reason), use, rejected);
    }

    private String withHints(ObjectNode failure, ReferenceUse use, String rejected) {
        failure.put("hint", "请核对本步骤清单中的来源、类型与版本。只用匹配的 outputId 重试，不要重复无效调用。"
                + "所需原文不可用时说明缺失，不要推算或编造原数据。");
        var choices = failure.putArray("availableOutputs");
        for (var entry : inputs.entrySet()) {
            Input input = entry.getValue();
            if (entry.getKey().equals(rejected)) continue;
            FlowOutputRef ref = input.ref;
            boolean savedVersion = ref != null && ref.getArtifactId() != null;
            boolean compatible = switch (use) {
                case INSPECT -> !"FILE".equals(input.kind) && !"IMAGE".equals(input.kind);
                case INPUT -> savedVersion;
                case CODE -> savedVersion && "CODE".equals(input.kind)
                        && Set.of("python","py","python3").contains(Objects.toString(ref.getLanguage(), "").toLowerCase(Locale.ROOT));
            };
            if (!compatible) continue;
            if (choices.size() >= MAX_HINTS) {
                failure.put("hasMore", true);
                break;
            }
            ObjectNode item = choices.addObject().put("outputId", entry.getKey()).put("step", input.step).put("type", input.kind);
            if (savedVersion) item.put("revision", ref.getRevision()).put("name", prefix(Objects.toString(ref.getName(), ""), 48));
            else if (ref != null) item.put("supportingOnly", true);
        }
        return failure.toString();
    }

    private String missing(String id) {
        return referenceError(ReferenceUse.INSPECT, id, "本步骤没有该引用，或指定版本已不可读");
    }

    public String inspect(String args, Map<String,Object> scope, RunArtifactService artifacts, ToolResultReferenceService results) {
        if (from(scope) != this) return MISSING;
        if (args == null || args.length() > 4096) return INVALID;
        String id = null;
        try {
            if (!(JSON.readTree(args) instanceof ObjectNode request)) return INVALID;
            for (var it = request.fieldNames(); it.hasNext();)
                if (!Set.of("outputId", "offset", "limit", "jsonPointer").contains(it.next())) return INVALID;
            id = request.path("outputId").asText("");
            Input item = inputs.get(id);
            if (item == null) return missing(id);
            if (item.ref != null && item.ref.getResultRef() != null) {
                if (results == null) return missing(id);
                request.remove("outputId");
                String response = results.inspect(request.put("resultRef", item.ref.getResultRef()).toString(), scope);
                // Preserve the evidence service's error code. Leave successful pages and range errors untouched.
                if (response != null && response.contains("RESULT_NOT_AVAILABLE")
                        && JSON.readTree(response) instanceof ObjectNode failure
                        && "RESULT_NOT_AVAILABLE".equals(failure.path("error").asText())) {
                    return withHints(failure, ReferenceUse.INSPECT, id);
                }
                return response;
            }
            if (request.has("jsonPointer") || !integer(request,"offset") || !integer(request,"limit")) return INVALID;
            int start = request.path("offset").asInt(0), size = request.path("limit").asInt(2000);
            if (start < 0 || size <= 0 || size > 4000) return INVALID;
            if ("FILE".equals(item.kind) || "IMAGE".equals(item.kind)) {
                return referenceError(ReferenceUse.INSPECT, id,
                        "此类型不能直接读取正文。如本步骤提供 run_python，可将该 outputId 放入 inputRefs 读取文件");
            }
            String body = item.text;
            if (item.ref != null && artifacts != null) {
                body = artifacts.readOutput(user, item.ref.getArtifactId(), item.ref.getRevision());
            }
            if (body == null) return missing(id);
            if (start > body.length() || start < body.length() && Character.isLowSurrogate(body.charAt(start))) return INVALID;
            int end = start + Math.min(size, body.length() - start);
            if (end < body.length() && Character.isLowSurrogate(body.charAt(end))) end--;
            if (end == start && start < body.length()) return INVALID;
            ObjectNode page = JSON.createObjectNode().put("ok", true).put("offset", start).put("originalChars", body.length());
            while (page.put("content", body.substring(start,end)).toString().length() > 5900) {
                end = start + (end - start) / 2;
                if (Character.isLowSurrogate(body.charAt(end))) end--;
            }
            if (end < body.length()) page.put("nextOffset", end);
            return page.put("hasMore", end < body.length()).toString();
        } catch (Exception unavailable) {
            StreamingActivityTracker.rethrowCancellation(unavailable);
            return missing(id);
        }
    }

    private static boolean integer(JsonNode n, String name) {
        return !n.has(name) || n.path(name).isIntegralNumber() && n.path(name).canConvertToInt();
    }

    private static String prefix(String text, int max) {
        if (text.length() <= max) return text;
        return text.substring(0, max > 0 && Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max);
    }
}
