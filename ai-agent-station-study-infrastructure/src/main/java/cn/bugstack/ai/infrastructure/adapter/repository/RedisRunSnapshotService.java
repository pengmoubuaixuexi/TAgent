package cn.bugstack.ai.infrastructure.adapter.repository;

import cn.bugstack.ai.domain.agent.model.entity.ExecuteCommandEntity;
import cn.bugstack.ai.domain.agent.service.execute.event.RunEventRecord;
import cn.bugstack.ai.domain.agent.service.execute.snapshot.RunSnapshot;
import cn.bugstack.ai.domain.agent.service.execute.snapshot.RunSnapshotService;
import cn.bugstack.ai.domain.agent.service.execute.snapshot.RunStepSnapshot;
import cn.bugstack.ai.domain.agent.service.execute.snapshot.FlowOutputRef;
import cn.bugstack.ai.domain.agent.service.execute.snapshot.ToolEvidenceRecord;
import com.alibaba.fastjson.JSON;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Slf4j
@Service
@ConditionalOnProperty(prefix = "agent.run-snapshot", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RedisRunSnapshotService implements RunSnapshotService {

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Value("${agent.run-snapshot.key-prefix:agent:run:snapshot:}")
    private String keyPrefix;

    @Value("${agent.run-snapshot.session-index-prefix:agent:run:snapshot:session:}")
    private String sessionIndexPrefix;

    @Value("${agent.run-snapshot.user-index-prefix:agent:run:snapshot:user:}")
    private String userIndexPrefix;

    @Value("${agent.run-snapshot.ttl-seconds:21600}")
    private long ttlSeconds;

    @Value("${agent.evidence-map.ttl-seconds:604800}")
    private long evidenceMapTtlSeconds;

    @Value("${agent.run-snapshot.max-content-chars:0}")
    private int maxContentChars;

    @Value("${agent.run-snapshot.session-index-size:30}")
    private int sessionIndexSize;

    @Value("${agent.run-snapshot.user-index-size:50}")
    private int userIndexSize;

    @Value("${agent.tool-results.max-stored-chars:262144}")
    private int maxToolResultChars = 262144;
    @Value("${agent.tool-results.max-evidence-per-run:100}")
    private int maxToolEvidencePerRun = 100;
    @Value("${agent.tool-results.max-stored-bytes-per-run:8388608}")
    private int maxToolEvidenceBytesPerRun = 8388608;

    // DAG siblings execute on the same worker. Serialize metadata read/merge/write per stripe
    // so one completion cannot erase another's content or receipts. Evidence and timeline have their own keys.
    private final java.util.concurrent.locks.ReentrantLock[] metadataLocks =
            java.util.stream.IntStream.range(0, 256).mapToObj(i -> new java.util.concurrent.locks.ReentrantLock())
                    .toArray(java.util.concurrent.locks.ReentrantLock[]::new);

    private java.util.concurrent.locks.ReentrantLock lockFor(String runId) {
        return metadataLocks[runId.hashCode() & (metadataLocks.length - 1)];
    }

    private static final DefaultRedisScript<Long> SAVE_TOOL_EVIDENCE = new DefaultRedisScript<>("""
        local raw = redis.call('GET', KEYS[1])
        if not raw then return 0 end
        local ok, metadata = pcall(cjson.decode, raw)
        if not ok or metadata.userId ~= ARGV[1] then return 0 end
        local previous = redis.call('HGET', KEYS[2], ARGV[2])
        if not previous and redis.call('HLEN', KEYS[2]) >= tonumber(ARGV[5]) then return 0 end
        local total = tonumber(redis.call('GET', KEYS[3]))
        if not total then
          total = 0
          for _, value in ipairs(redis.call('HVALS', KEYS[2])) do total = total + string.len(value) end
        end
        local nextTotal = total - (previous and string.len(previous) or 0) + string.len(ARGV[3])
        if nextTotal > tonumber(ARGV[6]) then return 0 end
        redis.call('HSET', KEYS[2], ARGV[2], ARGV[3])
        redis.call('EXPIRE', KEYS[2], ARGV[4])
        redis.call('SET', KEYS[3], tostring(nextTotal), 'EX', ARGV[4])
        return 1
        """, Long.class);

    @Override
    public void startRun(ExecuteCommandEntity request, String agentType, String agentName) {
        if (request == null || blank(request.getRunId())) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            RunSnapshot existing = findMetadata(request.getRunId()).orElse(null);
            RunSnapshot snapshot = existing != null ? existing : RunSnapshot.builder()
                    .runId(request.getRunId())
                    .createdAt(now)
                    .steps(new ArrayList<>())
                    .build();
            snapshot.setSessionId(request.getSessionId());
            snapshot.setUserId(request.getUserId());
            snapshot.setAgentId(request.getAiAgentId());
            snapshot.setAgentVersion(request.getAgentVersion());
            snapshot.setAgentName(agentName);
            snapshot.setAgentType(agentType);
            snapshot.setOriginalMessage(request.getMessage());
            // Each list is its own instance: fastjson writes a repeated instance (e.g. the shared List.of())
            // as {"$ref":…}, which broke the stored snapshot of every run without attachments.
            snapshot.setImages(request.getImages() == null ? new ArrayList<>() : request.getImages().stream()
                    .filter(java.util.Objects::nonNull)
                    .map(image -> cn.bugstack.ai.domain.agent.model.entity.ChatImageRef.builder()
                            .attachmentId(image.getAttachmentId())
                            .sourceType(image.getSourceType())
                            .sourceUrl(image.getSourceUrl())
                            .mimeType(image.getMimeType())
                            .name(image.getName())
                            .size(image.getSize())
                            .sha256(image.getSha256())
                            .build())
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new)));
            snapshot.setAttachments(request.getAttachments() == null ? new ArrayList<>() : request.getAttachments().stream()
                    .filter(java.util.Objects::nonNull)
                    .map(file -> cn.bugstack.ai.domain.agent.model.entity.ChatFileRef.builder()
                            .attachmentId(file.getAttachmentId())
                            .kind(file.getKind())
                            .status(file.getStatus())
                            .fileName(file.getFileName())
                            .mimeType(file.getMimeType())
                            .fileKind(file.getFileKind())
                            .size(file.getSize())
                            .artifactId(file.getArtifactId())
                            .artifactRevision(file.getArtifactRevision())
                            .artifactFormat(file.getArtifactFormat())
                            .parseStatus(file.getParseStatus())
                            .build())
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new)));
            snapshot.setSourceRunId(request.getSourceRunId());
            snapshot.setRedoFromStep(request.getRedoFromStep());
            snapshot.setStatus(STATUS_RUNNING);
            snapshot.setLastError(null);
            snapshot.setUpdatedAt(now);
            snapshot.setExpiresAt(now + Math.max(60, ttlSeconds) * 1000L);
            save(snapshot);
            publishStatus(snapshot);
            indexBySession(snapshot);
            indexByUser(snapshot);
        } catch (Exception e) {
            log.warn("[RunSnapshot] startRun failed runId={} err={}", request.getRunId(), e.getMessage());
        }
    }

    @Override
    public Optional<String> findStatus(String runId) {
        if (blank(runId)) return Optional.empty();
        try {
            // Only eval sessions have a status sidecar. Legacy snapshots still work and polls
            // never refresh the TTL of all the run's keys.
            String status = stringRedisTemplate.opsForValue().get(statusKey(runId));
            if (!blank(status)) return Optional.of(status);
            String metadata = stringRedisTemplate.opsForValue().get(key(runId));
            return blank(metadata) ? Optional.empty() : Optional.ofNullable(JSON.parseObject(metadata).getString("status"));
        } catch (RuntimeException failure) {
            log.warn("[RunSnapshot] status unavailable runId={}", runId, failure);
            return Optional.empty();
        }
    }

    @Override
    public Optional<RunSnapshot> find(String runId) {
        Optional<RunSnapshot> metadata = findMetadata(runId);
        if (metadata.isEmpty()) return metadata;
        try {
            RunSnapshot snapshot = metadata.get();
            String timelineJson = stringRedisTemplate.opsForValue().get(timelineKey(runId));
            if (!blank(timelineJson)) {
                com.alibaba.fastjson.JSONObject timeline = JSON.parseObject(timelineJson);
                snapshot.setTimelineEvents(timeline.getJSONArray("events") == null
                        ? new ArrayList<>()
                        : timeline.getJSONArray("events").toJavaList(RunEventRecord.class));
                snapshot.setLastEventId(timeline.getString("lastEventId"));
            }
            Map<Object, Object> toolRows = stringRedisTemplate.opsForHash().entries(toolEvidenceKey(runId));
            if (toolRows != null && !toolRows.isEmpty()) {
                List<ToolEvidenceRecord> records = toolRows.values().stream()
                        .map(String::valueOf)
                        .map(value -> JSON.parseObject(value, ToolEvidenceRecord.class))
                        .sorted(Comparator.comparingLong(value -> value.getCreatedAt() == null ? Long.MAX_VALUE : value.getCreatedAt()))
                        .toList();
                snapshot.setToolEvidences(records);
            }
            return Optional.of(snapshot);
        } catch (Exception e) {
            log.warn("[RunSnapshot] timeline find failed runId={} err={}", runId, e.getMessage());
            return metadata;
        }
    }

    private Optional<RunSnapshot> findMetadata(String runId) {
        if (blank(runId)) {
            return Optional.empty();
        }
        try {
            Duration ttl = runTtl();
            String json = stringRedisTemplate.opsForValue().getAndExpire(key(runId), ttl);
            if (blank(json)) {
                return Optional.empty();
            }
            RunSnapshot snapshot = JSON.parseObject(json, RunSnapshot.class);
            if (snapshot == null) return Optional.empty();
            snapshot.setExpiresAt(System.currentTimeMillis() + ttl.toMillis());
            renewRunFamilyTtl(snapshot, ttl);
            return Optional.of(snapshot);
        } catch (Exception e) {
            log.warn("[RunSnapshot] find failed runId={} err={}", runId, e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public List<RunSnapshot> listRecent(String sessionId, int limit) {
        if (blank(sessionId)) {
            return List.of();
        }
        int effectiveLimit = Math.max(1, Math.min(limit <= 0 ? 10 : limit, 30));
        try {
            List<String> runIds = stringRedisTemplate.opsForList().range(sessionIndexKey(sessionId), 0, sessionIndexSize - 1);
            if (runIds == null || runIds.isEmpty()) {
                return List.of();
            }
            List<RunSnapshot> result = new ArrayList<>();
            for (String runId : runIds) {
                findMetadata(runId).ifPresent(snapshot -> {
                    if (sessionId.equals(snapshot.getSessionId()) && result.size() < effectiveLimit) {
                        result.add(snapshot);
                    }
                });
                if (result.size() >= effectiveLimit) {
                    break;
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("[RunSnapshot] listRecent failed sessionId={} err={}", sessionId, e.getMessage());
            return List.of();
        }
    }

    @Override
    public List<RunSnapshot> listRecentByUser(String userId, int limit) {
        if (blank(userId)) {
            return List.of();
        }
        int effectiveLimit = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 50));
        try {
            List<String> runIds = stringRedisTemplate.opsForList()
                    .range(userIndexKey(userId), 0, Math.max(0, userIndexSize - 1));
            if (runIds == null || runIds.isEmpty()) {
                return List.of();
            }
            List<RunSnapshot> result = new ArrayList<>();
            for (String runId : runIds) {
                findMetadata(runId).ifPresent(snapshot -> {
                    if (userId.equals(snapshot.getUserId()) && result.size() < effectiveLimit) {
                        result.add(snapshot);
                    }
                });
                if (result.size() >= effectiveLimit) {
                    break;
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("[RunSnapshot] listRecentByUser failed userId={} err={}", userId, e.getMessage());
            return List.of();
        }
    }

    @Override
    public void recordStep(String runId,
                           String stepId,
                           String title,
                           String type,
                           Integer stepNo,
                           String content,
                           String status) {
        recordStepWithOutputs(runId, stepId, title, type, stepNo, content, status, null);
    }

    @Override
    public void recordStepWithOutputs(String runId, String stepId, String title, String type, Integer stepNo,
                                      String content, String status, List<FlowOutputRef> outputs) {
        if (blank(runId) || blank(content)) {
            return;
        }
        var lock = lockFor(runId);
        lock.lock();
        try {
            RunSnapshot snapshot = findMetadata(runId).orElseGet(() -> {
                long now = System.currentTimeMillis();
                return RunSnapshot.builder()
                        .runId(runId)
                        .status(STATUS_RUNNING)
                        .createdAt(now)
                        .updatedAt(now)
                        .expiresAt(now + Math.max(60, ttlSeconds) * 1000L)
                        .steps(new ArrayList<>())
                        .build();
            });
            List<RunStepSnapshot> steps = snapshot.getSteps();
            if (steps == null) {
                steps = new ArrayList<>();
                snapshot.setSteps(steps);
            }
            String resolvedStepId = !blank(stepId) ? stepId : fallbackStepId(type, title, stepNo, steps.size() + 1);
            RunStepSnapshot step = findStep(steps, resolvedStepId).orElse(null);
            long now = System.currentTimeMillis();
            String clipped = clip(content, maxContentChars);
            if (step == null) {
                step = RunStepSnapshot.builder()
                        .ordinal(steps.size() + 1)
                        .createdAt(now)
                        .build();
                steps.add(step);
            }
            step.setStepNo(stepNo);
            step.setStepId(resolvedStepId);
            step.setTitle(!blank(title) ? title : defaultTitle(type, stepNo));
            step.setType(type);
            step.setStatus(!blank(status) ? status : STATUS_COMPLETED);
            step.setContent(clipped);
            step.setOutputs(outputs);
            step.setPreview(preview(clipped));
            step.setInherited(Boolean.FALSE);
            step.setUpdatedAt(now);
            normalizeOrdinals(steps);
            snapshot.setUpdatedAt(now);
            save(snapshot);
        } catch (Exception e) {
            log.warn("[RunSnapshot] recordStep failed runId={} stepId={} err={}", runId, stepId, e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void recordExtraToolNeeds(String runId, List<String> needs) {
        if (blank(runId) || needs == null || needs.isEmpty()) {
            return;
        }
        var lock = lockFor(runId);
        lock.lock();
        try {
            RunSnapshot snapshot = findMetadata(runId).orElse(null);
            if (snapshot == null) {
                return;
            }
            LinkedHashSet<String> merged = new LinkedHashSet<>();
            if (snapshot.getExtraToolNeeds() != null) {
                merged.addAll(snapshot.getExtraToolNeeds());
            }
            for (String n : needs) {
                if (n != null && !n.isBlank()) {
                    merged.add(n.trim());
                }
            }
            snapshot.setExtraToolNeeds(new ArrayList<>(merged));
            snapshot.setUpdatedAt(System.currentTimeMillis());
            save(snapshot);
        } catch (Exception e) {
            log.warn("[RunSnapshot] recordExtraToolNeeds failed runId={} err={}", runId, e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void recordTimeline(String runId, List<RunEventRecord> events, String lastEventId) {
        if (blank(runId)) return;
        try {
            RunSnapshot snapshot = findMetadata(runId).orElse(null);
            if (snapshot == null) return;
            Map<String, Object> timeline = new LinkedHashMap<>();
            timeline.put("events", events == null ? new ArrayList<>() : new ArrayList<>(events));
            timeline.put("lastEventId", lastEventId);
            timeline.put("updatedAt", System.currentTimeMillis());
            Duration ttl = runTtl();
            snapshot.setExpiresAt(System.currentTimeMillis() + ttl.toMillis());
            stringRedisTemplate.opsForValue().set(timelineKey(runId), JSON.toJSONString(timeline), ttl);
        } catch (Exception error) {
            log.warn("[RunSnapshot] recordTimeline failed runId={} err={}", runId, error.getMessage());
        }
    }

    @Override
    public void recordToolEvidence(String runId, ToolEvidenceRecord evidence) {
        if (blank(runId) || evidence == null || blank(evidence.getEvidenceId())) return;
        try {
            RunSnapshot snapshot = findMetadata(runId).orElse(null);
            if (snapshot == null) return;
            saveToolEvidence(runId, snapshot.getUserId(), evidence);
        } catch (Exception error) {
            log.warn("[RunSnapshot] recordToolEvidence failed runId={} evidenceId={} err={}",
                    runId, evidence.getEvidenceId(), error.getMessage());
        }
    }

    @Override
    public boolean saveToolEvidence(String runId, String userId, ToolEvidenceRecord evidence) {
        if (blank(runId) || blank(userId) || evidence == null || blank(evidence.getEvidenceId())
                || evidence.getOutput() == null || evidence.getOutput().length() > Math.max(1024, Math.min(2_000_000, maxToolResultChars))) return false;
        try {
            Long result = stringRedisTemplate.execute(SAVE_TOOL_EVIDENCE,
                    List.of(key(runId), toolEvidenceKey(runId), toolEvidenceSizeKey(runId)), userId,
                    evidence.getEvidenceId(), JSON.toJSONString(evidence), String.valueOf(runTtl().toSeconds()),
                    String.valueOf(Math.max(1, Math.min(1000, maxToolEvidencePerRun))),
                    String.valueOf(Math.max(1024, Math.min(64 * 1024 * 1024, maxToolEvidenceBytesPerRun))));
            return Long.valueOf(1L).equals(result);
        } catch (Exception error) {
            log.warn("[RunSnapshot] acknowledged evidence write failed runId={} evidenceId={}", runId, evidence.getEvidenceId());
            return false;
        }
    }

    @Override
    public Optional<ToolEvidenceRecord> findToolEvidence(String runId, String userId, String evidenceId) {
        if (blank(runId) || blank(userId) || blank(evidenceId)) return Optional.empty();
        try {
            String raw = stringRedisTemplate.opsForValue().get(key(runId));
            if (blank(raw)) return Optional.empty();
            RunSnapshot metadata = JSON.parseObject(raw, RunSnapshot.class);
            if (metadata == null || !userId.equals(metadata.getUserId())) return Optional.empty();
            Object stored = stringRedisTemplate.opsForHash().get(toolEvidenceKey(runId), evidenceId);
            if (stored == null) return Optional.empty();
            return Optional.ofNullable(JSON.parseObject(String.valueOf(stored), ToolEvidenceRecord.class));
        } catch (Exception error) {
            log.debug("[RunSnapshot] evidence read unavailable runId={} evidenceId={}", runId, evidenceId);
            return Optional.empty();
        }
    }

    @Override
    public Optional<Map<String, Object>> findEvidenceMap(String runId, String signature) {
        if (blank(runId) || blank(signature)) return Optional.empty();
        try {
            String json = stringRedisTemplate.opsForValue().get(evidenceMapKey(runId));
            if (blank(json)) return Optional.empty();
            com.alibaba.fastjson.JSONObject cached = JSON.parseObject(json);
            if (!signature.equals(cached.getString("signature"))) return Optional.empty();
            com.alibaba.fastjson.JSONObject data = cached.getJSONObject("data");
            if (data == null) return Optional.empty();
            stringRedisTemplate.expire(evidenceMapKey(runId), evidenceMapTtl());
            return Optional.of(new LinkedHashMap<>(data));
        } catch (Exception error) {
            log.warn("[RunSnapshot] findEvidenceMap failed runId={} err={}", runId, error.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public Optional<Map<String, Object>> findEvidenceMap(String runId) {
        if (blank(runId)) return Optional.empty();
        try {
            String json = stringRedisTemplate.opsForValue().get(evidenceMapKey(runId));
            if (blank(json)) return Optional.empty();
            com.alibaba.fastjson.JSONObject cached = JSON.parseObject(json);
            com.alibaba.fastjson.JSONObject data = cached.getJSONObject("data");
            if (data == null) return Optional.empty();
            stringRedisTemplate.expire(evidenceMapKey(runId), evidenceMapTtl());
            return Optional.of(new LinkedHashMap<>(data));
        } catch (Exception error) {
            log.warn("[RunSnapshot] findLatestEvidenceMap failed runId={} err={}", runId, error.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void saveEvidenceMap(String runId, String signature, Map<String, Object> evidenceMap) {
        if (blank(runId) || blank(signature) || evidenceMap == null) return;
        try {
            Map<String, Object> cached = new LinkedHashMap<>();
            cached.put("signature", signature);
            cached.put("data", evidenceMap);
            // Only overwrite after the caller has a complete, validated map.
            // A failed regeneration therefore leaves the previous value untouched.
            stringRedisTemplate.opsForValue().set(
                    evidenceMapKey(runId), JSON.toJSONString(cached,
                            com.alibaba.fastjson.serializer.SerializerFeature.DisableCircularReferenceDetect), evidenceMapTtl());
        } catch (Exception error) {
            log.warn("[RunSnapshot] saveEvidenceMap failed runId={} err={}", runId, error.getMessage());
        }
    }

    @Override
    public void recordFlowPlan(String runId,
                               Map<String, String> stepsMap,
                               Map<Integer, Set<Integer>> stepDependencies) {
        if (blank(runId) || stepsMap == null || stepsMap.isEmpty()) {
            return;
        }
        var lock = lockFor(runId);
        lock.lock();
        try {
            RunSnapshot snapshot = findMetadata(runId).orElse(null);
            if (snapshot == null) {
                return;
            }
            Map<String, String> stepsCopy = new LinkedHashMap<>();
            stepsMap.forEach((key, value) -> {
                if (!blank(key) && !blank(value)) {
                    stepsCopy.put(key, value);
                }
            });
            Map<Integer, Set<Integer>> depsCopy = new LinkedHashMap<>();
            if (stepDependencies != null) {
                stepDependencies.forEach((stepNo, deps) -> {
                    if (stepNo != null) {
                        depsCopy.put(stepNo, deps == null
                                ? new LinkedHashSet<>()
                                : new LinkedHashSet<>(deps));
                    }
                });
            }
            snapshot.setFlowPlanSteps(stepsCopy);
            snapshot.setFlowPlanDependencies(depsCopy);
            snapshot.setUpdatedAt(System.currentTimeMillis());
            save(snapshot);
        } catch (Exception e) {
            log.warn("[RunSnapshot] recordFlowPlan failed runId={} err={}", runId, e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void recordStepContent(String runId,
                                  String stepId,
                                  String title,
                                  String type,
                                  Integer stepNo,
                                  String stepContent) {
        if (blank(runId) || blank(stepContent)) {
            return;
        }
        var lock = lockFor(runId);
        lock.lock();
        try {
            RunSnapshot snapshot = findMetadata(runId).orElseGet(() -> {
                long now = System.currentTimeMillis();
                return RunSnapshot.builder()
                        .runId(runId)
                        .status(STATUS_RUNNING)
                        .createdAt(now)
                        .updatedAt(now)
                        .expiresAt(now + Math.max(60, ttlSeconds) * 1000L)
                        .steps(new ArrayList<>())
                        .build();
            });
            List<RunStepSnapshot> steps = snapshot.getSteps();
            if (steps == null) {
                steps = new ArrayList<>();
                snapshot.setSteps(steps);
            }
            String resolvedStepId = !blank(stepId) ? stepId : fallbackStepId(type, title, stepNo, steps.size() + 1);
            RunStepSnapshot step = findStep(steps, resolvedStepId).orElse(null);
            long now = System.currentTimeMillis();
            if (step == null) {
                step = RunStepSnapshot.builder()
                        .ordinal(steps.size() + 1)
                        .createdAt(now)
                        .build();
                steps.add(step);
            }
            step.setStepNo(stepNo);
            step.setStepId(resolvedStepId);
            step.setTitle(!blank(title) ? title : defaultTitle(type, stepNo));
            step.setType(type);
            step.setStatus(!blank(step.getStatus()) ? step.getStatus() : STATUS_RUNNING);
            step.setStepContent(clip(stepContent, maxContentChars));
            step.setInherited(Boolean.FALSE);
            step.setUpdatedAt(now);
            normalizeOrdinals(steps);
            snapshot.setUpdatedAt(now);
            save(snapshot);
        } catch (Exception e) {
            log.warn("[RunSnapshot] recordStepContent failed runId={} stepId={} err={}", runId, stepId, e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void markStatus(String runId, String status, String lastError) {
        if (blank(runId)) {
            return;
        }
        var lock = lockFor(runId);
        lock.lock();
        try {
            RunSnapshot snapshot = findMetadata(runId).orElse(null);
            if (snapshot == null) {
                return;
            }
            snapshot.setStatus(!blank(status) ? status : snapshot.getStatus());
            snapshot.setLastError(lastError);
            var runtime = cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry.find(runId);
            if (runtime != null && java.util.Objects.equals(snapshot.getUserId(), runtime.ownerUserId()))
                snapshot.setDelivery(runtime.delivery().snapshot());
            snapshot.setUpdatedAt(System.currentTimeMillis());
            save(snapshot);
            publishStatus(snapshot);
        } catch (Exception e) {
            log.warn("[RunSnapshot] markStatus failed runId={} status={} err={}", runId, status, e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<String> buildRedoContext(String sourceRunId, Integer redoFromStep, String sessionId) {
        RunSnapshot snapshot = findMetadata(sourceRunId).orElse(null);
        if (snapshot == null || !sameSession(snapshot, sessionId)) {
            return Optional.empty();
        }
        List<RunStepSnapshot> steps = sortedSteps(snapshot);
        if (steps.isEmpty()) {
            return Optional.empty();
        }
        int targetOrdinal = normalizeTargetOrdinal(redoFromStep, steps.size());
        StringBuilder sb = new StringBuilder();
        sb.append("【历史运行快照】\n");
        sb.append("原始 runId: ").append(sourceRunId).append('\n');
        if (!blank(snapshot.getOriginalMessage())) {
            sb.append("原始用户请求: ").append(snapshot.getOriginalMessage()).append("\n\n");
        }
        RunStepSnapshot targetStep = steps.stream()
                .filter(step -> ordinal(step) == targetOrdinal)
                .findFirst()
                .orElse(null);
        Set<Integer> flowRedoSet = flowRedoSet(snapshot, targetStep);
        List<RunStepSnapshot> inheritedSource = selectInheritedSourceSteps(steps, targetOrdinal, flowRedoSet);
        String targetLabel = targetStep != null ? displayStepLabel(targetStep) : "Step" + targetOrdinal;
        sb.append("用户要求从 ").append(targetLabel).append(" 开始修正。");
        if (flowRedoSet.isEmpty()) {
            sb.append(targetLabel).append(" 之前的内容视为已沿用上下文；目标步骤及其后续步骤需要重新生成。\n\n");
        } else {
            sb.append("目标执行步骤及所有依赖它的传递后代需要重新生成；其余无关 DAG 分支沿用原结果。\n\n");
        }

        sb.append("【重做语义】\n");
        sb.append("- 用户本次输入是对历史运行的修订指令，不是一个需要直接回答的新普通问题。\n");
        sb.append("- 本轮有效需求 = 原始用户请求 + 用户本次修订指令；两者冲突时，以用户本次修订指令为准。\n");
        sb.append("- 如果用户本次修订指出历史运行理解错了，请围绕被纠正后的真实需求重新执行。\n");
        sb.append("- 旧目标步骤只作为被重做步骤的反例/待修订材料；后续步骤只使用本轮新输出。\n");
        sb.append("- 质量检查只审查本轮新输出，不要因为旧目标步骤本身错误而判定失败；只有新输出重复了旧错误，才据此判定失败。\n\n");

        if (!inheritedSource.isEmpty()) {
            sb.append("【已沿用步骤】\n");
            for (RunStepSnapshot step : inheritedSource) {
                appendStep(sb, step);
            }
            sb.append('\n');
        }

        return Optional.of(sb.toString());
    }

    @Override
    public Optional<String> buildRedoTargetStepContext(String sourceRunId, Integer redoFromStep, String sessionId) {
        RunSnapshot snapshot = findMetadata(sourceRunId).orElse(null);
        if (snapshot == null || !sameSession(snapshot, sessionId)) {
            return Optional.empty();
        }
        List<RunStepSnapshot> steps = sortedSteps(snapshot);
        if (steps.isEmpty()) {
            return Optional.empty();
        }
        int targetOrdinal = normalizeTargetOrdinal(redoFromStep, steps.size());
        RunStepSnapshot targetStep = steps.stream()
                .filter(step -> ordinal(step) == targetOrdinal)
                .findFirst()
                .orElse(null);
        if (targetStep == null) {
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder();
        String targetLabel = displayStepLabel(targetStep);
        sb.append("【被重做的旧").append(targetLabel).append("，仅供当前目标步骤修订参考】\n");
        sb.append("- 下面内容不是本轮新输出，也不是后续步骤需要继续相信的事实。\n");
        sb.append("- 当前目标步骤应参考它暴露的问题进行修订；后续步骤只使用本轮新生成的结果。\n\n");
        for (RunStepSnapshot step : steps) {
            if (ordinal(step) == targetOrdinal) {
                appendStep(sb, step);
                break;
            }
        }
        return Optional.of(sb.toString());
    }

    @Override
    public List<RunStepSnapshot> inheritedSteps(String sourceRunId, Integer redoFromStep, String sessionId) {
        RunSnapshot snapshot = findMetadata(sourceRunId).orElse(null);
        if (snapshot == null || !sameSession(snapshot, sessionId)) {
            return List.of();
        }
        List<RunStepSnapshot> steps = sortedSteps(snapshot);
        if (steps.isEmpty()) {
            return List.of();
        }
        int targetOrdinal = normalizeTargetOrdinal(redoFromStep, steps.size());
        RunStepSnapshot targetStep = steps.stream()
                .filter(step -> ordinal(step) == targetOrdinal)
                .findFirst()
                .orElse(null);
        Set<Integer> flowRedoSet = flowRedoSet(snapshot, targetStep);
        List<RunStepSnapshot> inherited = new ArrayList<>();
        for (RunStepSnapshot step : selectInheritedSourceSteps(steps, targetOrdinal, flowRedoSet)) {
            RunStepSnapshot copy = RunStepSnapshot.builder()
                    .ordinal(step.getOrdinal())
                    .stepNo(step.getStepNo())
                    .stepId(step.getStepId())
                    .title(step.getTitle())
                    .displayLabel(displayStepLabel(step))
                    .type(step.getType())
                    .status(step.getStatus())
                    .inherited(Boolean.TRUE)
                    .preview(step.getPreview())
                    .content(step.getContent())
                    .outputs(step.getOutputs() == null ? null : step.getOutputs().stream()
                            .filter(o -> o != null && o.getArtifactId() != null).toList())
                    .stepContent(step.getStepContent())
                    .createdAt(step.getCreatedAt())
                    .updatedAt(step.getUpdatedAt())
                    .build();
            inherited.add(copy);
        }
        return inherited;
    }

    /**
     * For a Flow execution card, redo means target + every transitive dependent.
     * Empty means this is a legacy/non-Flow target and ordinal semantics should be retained.
     */
    private Set<Integer> flowRedoSet(RunSnapshot snapshot, RunStepSnapshot targetStep) {
        if (snapshot == null || targetStep == null || blank(targetStep.getStepId())
                || !targetStep.getStepId().startsWith("flow_step4_execute_step_")
                || snapshot.getFlowPlanDependencies() == null
                || snapshot.getFlowPlanDependencies().isEmpty()) {
            return Set.of();
        }
        Integer targetStepNo = targetStep.getStepNo();
        if (targetStepNo == null) {
            targetStepNo = parseTrailingNumber(targetStep.getStepId(), "flow_step4_execute_step_");
        }
        if (targetStepNo == null || targetStepNo <= 0) {
            return Set.of();
        }
        return collectFlowRedoTargets(targetStepNo, snapshot.getFlowPlanDependencies());
    }

    private Set<Integer> collectFlowRedoTargets(int targetStepNo,
                                                Map<Integer, Set<Integer>> dependencies) {
        Set<Integer> redoSet = new LinkedHashSet<>();
        redoSet.add(targetStepNo);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<Integer, Set<Integer>> entry : dependencies.entrySet()) {
                Integer stepNo = entry.getKey();
                if (stepNo == null || redoSet.contains(stepNo)) {
                    continue;
                }
                Set<Integer> stepDependencies = entry.getValue();
                if (stepDependencies != null && stepDependencies.stream().anyMatch(redoSet::contains)) {
                    redoSet.add(stepNo);
                    changed = true;
                }
            }
        }
        return redoSet;
    }

    /**
     * Flow uses dependency semantics: keep every completed execution branch outside the redo set.
     * Planning/thinking steps before the selected card are still inherited. Old snapshots keep the ordinal rule.
     */
    private List<RunStepSnapshot> selectInheritedSourceSteps(List<RunStepSnapshot> steps,
                                                            int targetOrdinal,
                                                            Set<Integer> flowRedoSet) {
        if (steps == null || steps.isEmpty()) {
            return List.of();
        }
        List<RunStepSnapshot> inherited = new ArrayList<>();
        for (RunStepSnapshot step : steps) {
            if (step == null) {
                continue;
            }
            boolean flowExecutionStep = !blank(step.getStepId())
                    && step.getStepId().startsWith("flow_step4_execute_step_");
            if (!flowRedoSet.isEmpty() && flowExecutionStep) {
                Integer stepNo = step.getStepNo() != null
                        ? step.getStepNo()
                        : parseTrailingNumber(step.getStepId(), "flow_step4_execute_step_");
                if (stepNo != null && !flowRedoSet.contains(stepNo)) {
                    inherited.add(step);
                }
            } else if (ordinal(step) < targetOrdinal) {
                inherited.add(step);
            }
        }
        return inherited;
    }

    private void save(RunSnapshot snapshot) {
        if (snapshot == null || blank(snapshot.getRunId())) {
            return;
        }
        Duration ttl = runTtl();
        snapshot.setExpiresAt(System.currentTimeMillis() + ttl.toMillis());
        com.alibaba.fastjson.JSONObject stored = (com.alibaba.fastjson.JSONObject) JSON.toJSON(snapshot);
        // Timeline is updated far more frequently than execution metadata. Keep
        // it in a sibling Redis value so token checkpoints cannot overwrite a
        // concurrent status/step update (or vice versa).
        stored.remove("timelineEvents");
        stored.remove("lastEventId");
        stored.remove("toolEvidences");
        stringRedisTemplate.opsForValue().set(
                key(snapshot.getRunId()), stored.toJSONString(), ttl);
        renewRunFamilyTtl(snapshot, ttl);
    }

    private Duration runTtl() {
        return Duration.ofSeconds(Math.max(60, ttlSeconds));
    }

    private Duration evidenceMapTtl() {
        return Duration.ofSeconds(Math.max(60, evidenceMapTtlSeconds));
    }

    private void renewRunFamilyTtl(RunSnapshot snapshot, Duration ttl) {
        if (snapshot == null || blank(snapshot.getRunId())) return;
        stringRedisTemplate.expire(timelineKey(snapshot.getRunId()), ttl);
        stringRedisTemplate.expire(toolEvidenceKey(snapshot.getRunId()), ttl);
        stringRedisTemplate.expire(toolEvidenceSizeKey(snapshot.getRunId()), ttl);
        if (!blank(snapshot.getSessionId())) {
            stringRedisTemplate.expire(sessionIndexKey(snapshot.getSessionId()), ttl);
        }
        if (!blank(snapshot.getUserId())) {
            stringRedisTemplate.expire(userIndexKey(snapshot.getUserId()), ttl);
        }
    }

    private void indexBySession(RunSnapshot snapshot) {
        if (snapshot == null || blank(snapshot.getSessionId()) || blank(snapshot.getRunId())) {
            return;
        }
        String key = sessionIndexKey(snapshot.getSessionId());
        stringRedisTemplate.opsForList().remove(key, 0, snapshot.getRunId());
        stringRedisTemplate.opsForList().leftPush(key, snapshot.getRunId());
        stringRedisTemplate.opsForList().trim(key, 0, Math.max(0, sessionIndexSize - 1));
        stringRedisTemplate.expire(key, Duration.ofSeconds(Math.max(60, ttlSeconds)));
    }

    private void indexByUser(RunSnapshot snapshot) {
        if (snapshot == null || blank(snapshot.getUserId()) || blank(snapshot.getRunId())) {
            return;
        }
        String key = userIndexKey(snapshot.getUserId());
        stringRedisTemplate.opsForList().remove(key, 0, snapshot.getRunId());
        stringRedisTemplate.opsForList().leftPush(key, snapshot.getRunId());
        stringRedisTemplate.opsForList().trim(key, 0, Math.max(0, userIndexSize - 1));
        stringRedisTemplate.expire(key, Duration.ofSeconds(Math.max(60, ttlSeconds)));
    }

    private Optional<RunStepSnapshot> findStep(List<RunStepSnapshot> steps, String stepId) {
        if (steps == null || blank(stepId)) {
            return Optional.empty();
        }
        return steps.stream()
                .filter(step -> step != null && stepId.equals(step.getStepId()))
                .findFirst();
    }

    private List<RunStepSnapshot> sortedSteps(RunSnapshot snapshot) {
        if (snapshot == null || snapshot.getSteps() == null) {
            return List.of();
        }
        return snapshot.getSteps().stream()
                .filter(step -> step != null && !blank(step.getContent()))
                .sorted(stepComparator())
                .toList();
    }

    private void normalizeOrdinals(List<RunStepSnapshot> steps) {
        if (steps == null) {
            return;
        }
        steps.sort(stepComparator());
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i) != null) {
                steps.get(i).setOrdinal(i + 1);
                steps.get(i).setDisplayLabel(displayStepLabel(steps.get(i)));
            }
        }
    }

    private Comparator<RunStepSnapshot> stepComparator() {
        return Comparator
                .comparingInt(this::sortOrder)
                .thenComparingLong(step -> step != null && step.getCreatedAt() != null ? step.getCreatedAt() : Long.MAX_VALUE);
    }

    private int sortOrder(RunStepSnapshot step) {
        if (step == null) {
            return Integer.MAX_VALUE;
        }
        String stepId = step.getStepId();
        if (!blank(stepId)) {
            Integer flowStep4No = parseTrailingNumber(stepId, "flow_step4_execute_step_");
            if (flowStep4No != null) {
                return 4000 + flowStep4No;
            }
            Integer fixedNo = parseTrailingNumber(stepId, "fixed_strategy_");
            if (fixedNo != null) {
                return 1000 + fixedNo;
            }
            if ("fixed_strategy".equals(stepId)) {
                return 1000;
            }
            if ("summary:final".equals(stepId) || stepId.startsWith("summary:")) {
                return 9000;
            }
            if (stepId.startsWith("thinking:")) {
                return thinkingSortOrder(step.getTitle());
            }
        }
        if ("summary".equals(step.getType())) {
            return 9000;
        }
        if ("error".equals(step.getType())) {
            return 9500;
        }
        if (step.getStepNo() != null) {
            return step.getStepNo() * 1000;
        }
        return ordinal(step);
    }

    private int thinkingSortOrder(String title) {
        String t = title == null ? "" : title;
        if (t.contains("工具") || t.contains("任务分析") || t.contains("需求分析")) {
            return 1000;
        }
        if (t.contains("规划") || t.contains("精确") || t.contains("精准")) {
            return 2000;
        }
        if (t.contains("解析") || t.contains("质量") || t.contains("评审")) {
            return 3000;
        }
        return 5000;
    }

    private boolean sameSession(RunSnapshot snapshot, String sessionId) {
        return blank(sessionId) || sessionId.equals(snapshot.getSessionId());
    }

    private int normalizeTargetOrdinal(Integer redoFromStep, int size) {
        int target = redoFromStep == null ? 1 : redoFromStep;
        if (target < 1) {
            return 1;
        }
        return Math.min(target, Math.max(1, size));
    }

    private int ordinal(RunStepSnapshot step) {
        return step != null && step.getOrdinal() != null ? step.getOrdinal() : Integer.MAX_VALUE;
    }

    private void appendStep(StringBuilder sb, RunStepSnapshot step) {
        if (step == null) {
            return;
        }
        String label = displayStepLabel(step);
        String title = !blank(step.getTitle()) ? step.getTitle() : defaultTitle(step.getType(), step.getStepNo());
        sb.append(label);
        if (!label.equals(title)) {
            sb.append(" - ").append(title);
        }
        sb.append(":\n");
        sb.append(step.getContent()).append("\n\n");
    }

    private String displayStepLabel(RunStepSnapshot step) {
        if (step == null) {
            return "Step";
        }
        String stepId = step.getStepId();
        if (!blank(stepId)) {
            if (stepId.startsWith("thinking:")) {
                String title = step.getTitle() == null ? "" : step.getTitle();
                if (title.contains("工具分析")) {
                    return "Step1";
                }
                if (title.contains("步骤规划")) {
                    return "Step2";
                }
                if (title.contains("计划解析")) {
                    return "Step3";
                }
            }
            Integer flowStep4No = parseTrailingNumber(stepId, "flow_step4_execute_step_");
            if (flowStep4No != null) {
                return "Step4_execute" + flowStep4No;
            }
            Integer fixedNo = parseTrailingNumber(stepId, "fixed_strategy_");
            if (fixedNo != null) {
                return "Fixed_" + fixedNo;
            }
            if ("fixed_strategy".equals(stepId)) {
                return "Fixed";
            }
            if ("summary:final".equals(stepId) || stepId.startsWith("summary:")) {
                return "最终回答";
            }
        }
        return "Step" + ordinal(step);
    }

    private Integer parseTrailingNumber(String value, String prefix) {
        if (blank(value) || !value.startsWith(prefix)) {
            return null;
        }
        String raw = value.substring(prefix.length());
        if (raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.replaceAll("[^0-9].*$", ""));
        } catch (Exception ignored) {
            return null;
        }
    }

    private String fallbackStepId(String type, String title, Integer stepNo, int ordinal) {
        String base = (!blank(type) ? type : "step") + ":" + (!blank(title) ? title : "untitled");
        if (stepNo != null) {
            base += ":" + stepNo;
        }
        return base + ":" + ordinal;
    }

    private String defaultTitle(String type, Integer stepNo) {
        if ("summary".equals(type)) {
            return "最终回答";
        }
        if ("error".equals(type)) {
            return "执行错误";
        }
        if ("execution".equals(type)) {
            return stepNo != null ? "执行步骤 " + stepNo : "执行步骤";
        }
        if ("supervision".equals(type)) {
            return "质量监督";
        }
        if ("analysis".equals(type)) {
            return "分析步骤";
        }
        return stepNo != null ? "Step " + stepNo : "Step";
    }

    private String preview(String content) {
        String normalized = content == null ? "" : content.replaceAll("\\s+", " ").trim();
        return normalized.length() > 120 ? normalized.substring(0, 120) + "..." : normalized;
    }

    private String clip(String value, int maxChars) {
        if (value == null) {
            return null;
        }
        if (maxChars <= 0) {
            return value;
        }
        int max = Math.max(1000, maxChars);
        if (value.length() <= max) {
            return value;
        }
        return value.substring(0, max) + "\n...(truncated)";
    }

    private String key(String runId) {
        return keyPrefix + runId;
    }

    private String statusKey(String runId) { return keyPrefix + "status:" + runId; }

    private void publishStatus(RunSnapshot snapshot) {
        if (snapshot.getSessionId() == null || !snapshot.getSessionId().startsWith("eval-")) return;
        try {
            stringRedisTemplate.opsForValue().set(statusKey(snapshot.getRunId()), snapshot.getStatus(), runTtl());
        } catch (RuntimeException unavailable) {
            // The metadata remains authoritative. Never leave a stale RUNNING marker after a failed write.
            try { stringRedisTemplate.delete(statusKey(snapshot.getRunId())); } catch (RuntimeException ignored) { }
            log.warn("[RunSnapshot] eval status cache unavailable runId={}", snapshot.getRunId());
        }
    }

    private String timelineKey(String runId) {
        return keyPrefix + "timeline:" + runId;
    }

    private String toolEvidenceKey(String runId) {
        return keyPrefix + "tool-evidence:" + runId;
    }

    private String toolEvidenceSizeKey(String runId) { return keyPrefix + "tool-evidence-size:" + runId; }

    private String evidenceMapKey(String runId) {
        return keyPrefix + "evidence-map:" + runId;
    }

    private String sessionIndexKey(String sessionId) {
        return sessionIndexPrefix + sessionId;
    }

    private String userIndexKey(String userId) {
        return userIndexPrefix + userId;
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
