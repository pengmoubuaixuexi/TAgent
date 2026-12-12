package cn.bugstack.ai.domain.agent.service.execute.event;

import cn.bugstack.ai.domain.agent.service.execute.snapshot.RunSnapshot;
import cn.bugstack.ai.domain.agent.service.execute.snapshot.RunSnapshotService;
import cn.bugstack.ai.domain.agent.service.notification.RunNotificationProjector;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Run output boundary. Execution publishes events here instead of owning a
 * browser connection. A failed SSE write only detaches that subscriber.
 */
@Slf4j
@Component
public class RunEventPublisher {
    @Autowired(required = false)
    private cn.bugstack.ai.domain.agent.adapter.repository.IRunHistoryRepository runHistory;

    @Autowired(required = false)
    private IRunEventStore eventStore;

    @Autowired(required = false)
    private RunSnapshotService runSnapshotService;

    @Autowired(required = false)
    private RunNotificationProjector notificationProjector;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Subscriber>> subscribers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TimelineAccumulator> timelines = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> sessionRunIds = new ConcurrentHashMap<>();
    private final AtomicLong localEventSequence = new AtomicLong();

    /** Budget notices reach the run's chat card like a model fallback notice. */
    @jakarta.annotation.PostConstruct
    public void listenToBudgets() {
        cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry.listener(
                new cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry.Listener() {
            @Override public void warned(cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry.State state, long used, long budget) {
                publishToRun(state.runId(), null, "run_budget_notice", Map.of("level", "WARNING",
                        "notice", "本次任务已用掉 " + used * 100 / budget + "% 的 Token 预算；用完后会做完当前阶段，再基于已完成的结果作答"));
            }
            @Override public void reached(cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry.State state, String reason) {
                publishToRun(state.runId(), null, "run_budget_notice", Map.of("level", "REACHED",
                        "notice", reason + "：当前阶段完成后不再开始新的步骤，直接基于已完成的结果作答"));
            }
        });
    }

    public void registerRun(String runId, String sessionId) {
        if (!blank(runId) && !blank(sessionId)) sessionRunIds.putIfAbsent(sessionId, runId);
    }

    public String currentRunId(String sessionId) {
        return blank(sessionId) ? null : sessionRunIds.get(sessionId);
    }

    /** User-supplied facts shared by the nodes of one active run, never by session or globally. */
    public List<Map<String, Object>> answeredUserInputs(String runId, String userId) {
        if (blank(runId) || blank(userId) || !sessionRunIds.containsValue(runId)) return List.of();
        // Seeding from the existing snapshot also retains answers when the same run is resumed.
        return timeline(runId).answeredUserInputs(userId);
    }

    public void attach(String runId, String sessionId, ResponseBodyEmitter emitter, String afterEventId) {
        if (blank(runId) || emitter == null) return;
        registerRun(runId, sessionId);
        Subscriber subscriber = new Subscriber(runId, emitter);
        subscribers.computeIfAbsent(runId, ignored -> new CopyOnWriteArrayList<>()).add(subscriber);
        emitter.onCompletion(() -> detach(runId, subscriber));
        emitter.onTimeout(() -> detach(runId, subscriber));
        emitter.onError(error -> detach(runId, subscriber));

        List<RunEventRecord> replay = List.of();
        if (eventStore != null) {
            try {
                replay = eventStore.readAfter(runId, afterEventId);
            } catch (Exception error) {
                log.warn("[RunEvent] replay failed runId={} after={}: {}",
                        runId, afterEventId, error.getMessage());
            }
        }
        subscriber.finishReplay(replay);
    }

    public String publish(String runId, String sessionId, String eventType, Object payload) {
        if (blank(runId) || blank(eventType) || payload == null) return null;
        String payloadJson = payload instanceof String value ? value : JSON.toJSONString(payload);
        // Waiting feedback is transient: no durable history, notification, snapshot or reconnect cursor.
        // Keep the normal subscriber queue so progress cannot overtake replay/start/end frames.
        if ("step_progress".equals(eventType) || "run_progress".equals(eventType)) {
            List<Subscriber> current = subscribers.get(runId);
            if (current != null) {
                RunEventRecord progress = RunEventRecord.builder().runId(runId).sessionId(sessionId)
                        .eventType(eventType).payloadJson(payloadJson).createdAt(System.currentTimeMillis()).build();
                for (Subscriber subscriber : current) {
                    if (!subscriber.accept(progress)) detach(runId, subscriber);
                }
            }
            return null;
        }
        RunEventRecord record = null;
        if (eventStore != null) {
            try {
                record = eventStore.append(runId, sessionId, eventType, payloadJson);
            } catch (Exception error) {
                log.warn("[RunEvent] append failed runId={} type={}: {}", runId, eventType, error.getMessage());
            }
        }
        if (record == null) {
            record = RunEventRecord.builder()
                    .eventId("local-" + localEventSequence.incrementAndGet())
                    .runId(runId)
                    .sessionId(sessionId)
                    .eventType(eventType)
                    .payloadJson(payloadJson)
                    .createdAt(System.currentTimeMillis())
                    .build();
        }

        if (notificationProjector != null) {
            notificationProjector.project(runId, sessionId, eventType, payloadJson);
        }
        cn.bugstack.ai.domain.agent.service.trace.RunTrace.event(runId, eventType, payloadJson);

        timeline(runId).append(record);
        List<Subscriber> current = subscribers.get(runId);
        if (current != null) {
            for (Subscriber subscriber : current) {
                if (!subscriber.accept(record)) detach(runId, subscriber);
            }
        }
        return record.getEventId();
    }

    public String publishCurrent(String sessionId, String eventType, Object payload) {
        String runId = currentRunId(sessionId);
        return runId == null ? null : publish(runId, sessionId, eventType, payload);
    }

    /** For request-layer sources that know the run but not always its session. */
    public String publishToRun(String runId, String sessionId, String eventType, Object payload) {
        if (blank(runId)) return null;
        String session = !blank(sessionId) ? sessionId : sessionRunIds.entrySet().stream()
                .filter(entry -> runId.equals(entry.getValue())).map(Map.Entry::getKey).findFirst().orElse(null);
        return publish(runId, session, eventType, payload);
    }

    public void checkpoint(String runId) {
        TimelineAccumulator timeline = timelines.get(runId);
        if (timeline != null) timeline.checkpoint(true);
    }

    public void finishRun(String runId) {
        if (blank(runId)) return;
        cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry.State budget =
                cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry.find(runId);
        try {
            if (budget != null) {
                String sessionId = sessionRunIds.entrySet().stream().filter(e -> runId.equals(e.getValue()))
                        .map(Map.Entry::getKey).findFirst().orElse(null);
                if (sessionId != null) {
                    Map<String,Object> summary = new java.util.LinkedHashMap<>(budget.snapshot());
                    summary.put("delivery", budget.delivery().snapshot());
                    publish(runId, sessionId, "run_budget", summary);
                }
            }
        } catch (RuntimeException error) {
            log.warn("[RunEvent] terminal diagnostics unavailable runId={}", runId);
        } finally {
            try {
                cn.bugstack.ai.domain.agent.service.execute.common.RunBudgetRegistry.finish(runId);
            } finally {
                // A failed persistence/projection must not retain browser subscribers or a session lock.
                TimelineAccumulator timeline = timelines.remove(runId);
                try {
                    if (timeline != null) timeline.checkpoint(true);
                } catch (RuntimeException error) {
                    log.warn("[RunEvent] terminal checkpoint unavailable runId={}", runId);
                } finally {
                    CopyOnWriteArrayList<Subscriber> current = subscribers.remove(runId);
                    if (current != null) {
                        for (Subscriber subscriber : current) subscriber.complete();
                    }
                    sessionRunIds.entrySet().removeIf(entry -> runId.equals(entry.getValue()));
                    cn.bugstack.ai.domain.agent.service.trace.RunTrace.finishRun(runId);
                }
            }
        }
    }

    private TimelineAccumulator timeline(String runId) {
        return timelines.computeIfAbsent(runId, id -> {
            List<RunEventRecord> seed = List.of();
            String lastEventId = null;
            if (runSnapshotService != null) {
                try {
                    RunSnapshot snapshot = runSnapshotService.find(id).orElse(null);
                    if (snapshot != null) {
                        seed = snapshot.getTimelineEvents() == null ? List.of() : snapshot.getTimelineEvents();
                        lastEventId = snapshot.getLastEventId();
                    }
                } catch (Exception error) {
                    log.debug("[RunEvent] timeline seed failed runId={}: {}", id, error.getMessage());
                }
            }
            return new TimelineAccumulator(id, seed, lastEventId);
        });
    }

    private void detach(String runId, Subscriber subscriber) {
        CopyOnWriteArrayList<Subscriber> current = subscribers.get(runId);
        if (current == null) return;
        current.remove(subscriber);
        if (current.isEmpty()) subscribers.remove(runId, current);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private final class TimelineAccumulator {
        private final String runId;
        private final List<RunEventRecord> compactEvents = new ArrayList<>();
        private String lastEventId;
        private long lastCheckpointAt;
        private long lastHistoryCheckpointAt;

        private TimelineAccumulator(String runId, List<RunEventRecord> seed, String lastEventId) {
            this.runId = runId;
            if (seed != null) compactEvents.addAll(seed);
            this.lastEventId = lastEventId;
        }

        private synchronized void append(RunEventRecord record) {
            if (!mergeToken(record)) compactEvents.add(record);
            lastEventId = record.getEventId();
            boolean milestone = !"token".equals(record.getEventType())
                    || System.currentTimeMillis() - lastCheckpointAt >= 1_000L;
            if (milestone) checkpoint(false);
        }

        private synchronized List<Map<String, Object>> answeredUserInputs(String userId) {
            Map<String, Map<String, Object>> answered = new LinkedHashMap<>();
            for (RunEventRecord event : compactEvents) {
                if (!"user_input_result".equals(event.getEventType())) continue;
                try {
                    JSONObject result = JSON.parseObject(event.getPayloadJson());
                    if (!"ANSWERED".equals(result.getString("status"))
                            || !userId.equals(result.getString("userId"))
                            || blank(result.getString("answer"))) continue;
                    String inputId = result.getString("inputId");
                    if (blank(inputId)) continue;
                    Map<String, Object> fact = new LinkedHashMap<>();
                    for (String key : List.of("step", "context", "questions", "answer")) {
                        if (result.get(key) != null) fact.put(key, result.get(key));
                    }
                    answered.put(inputId, Map.copyOf(fact));
                } catch (RuntimeException ignored) {
                    // Legacy/unreadable events cannot be treated as an authenticated answer.
                }
            }
            return List.copyOf(answered.values());
        }

        /** Compact adjacent token events for the snapshot while Stream keeps exact chunks. */
        private boolean mergeToken(RunEventRecord incoming) {
            if (!"token".equals(incoming.getEventType()) || compactEvents.isEmpty()) return false;
            int previousIndex = compactEvents.size() - 1;
            RunEventRecord previous = compactEvents.get(previousIndex);
            if (!"token".equals(previous.getEventType())) return false;
            try {
                JSONObject left = JSON.parseObject(previous.getPayloadJson());
                JSONObject right = JSON.parseObject(incoming.getPayloadJson());
                if (!java.util.Objects.equals(left.getString("stepId"), right.getString("stepId"))) return false;
                String token = right.getString("token");
                if (!"[DONE]".equals(token)) {
                    left.put("token", string(left.getString("token")) + string(token));
                }
                // A published record may simultaneously be referenced by a
                // reconnect subscriber's replay buffer. Never mutate it in
                // place: doing so changes that buffer's payload/cursor and can
                // make the same token appear twice after replay.
                RunEventRecord merged = RunEventRecord.builder()
                        .eventId(incoming.getEventId())
                        .runId(previous.getRunId())
                        .sessionId(previous.getSessionId())
                        .eventType(previous.getEventType())
                        .payloadJson(left.toJSONString())
                        .createdAt(incoming.getCreatedAt())
                        .build();
                compactEvents.set(previousIndex, merged);
                return true;
            } catch (Exception ignored) {
                return false;
            }
        }

        private synchronized void checkpoint(boolean force) {
            if (compactEvents.isEmpty()) return;
            long now = System.currentTimeMillis();
            if (!force && now - lastCheckpointAt < 250L) return;
            if(runSnapshotService!=null) {
                try { runSnapshotService.recordTimeline(runId, new ArrayList<>(compactEvents), lastEventId); }
                catch(RuntimeException error) {log.warn("[RunEvent] snapshot checkpoint unavailable runId={}",runId);}
            }
            if(runHistory!=null && (force||now-lastHistoryCheckpointAt>=1000L)) {
                try { runHistory.checkpoint(runId,new ArrayList<>(compactEvents));lastHistoryCheckpointAt=now; }
                catch(RuntimeException error) {log.warn("[RunHistory] diagnostic checkpoint unavailable runId={}",runId);}
            }
            lastCheckpointAt = now;
        }

        private String string(String value) {
            return value == null ? "" : value;
        }
    }

    private static final class Subscriber {
        private final String runId;
        private final ResponseBodyEmitter emitter;
        private final ConcurrentLinkedQueue<RunEventRecord> buffered = new ConcurrentLinkedQueue<>();
        private final AtomicBoolean draining = new AtomicBoolean();
        private boolean replaying = true;
        private volatile boolean active = true;

        private Subscriber(String runId, ResponseBodyEmitter emitter) {
            this.runId = runId;
            this.emitter = emitter;
        }

        private boolean accept(RunEventRecord record) {
            boolean shouldDrain;
            synchronized (this) {
                if (!active) return false;
                buffered.add(record);
                shouldDrain = !replaying;
            }
            // Never perform emitter I/O while holding the Subscriber monitor.
            // Legacy RunAwareResponseBodyEmitter.send() captures an event while callers may already
            // hold the emitter monitor; the inverse Subscriber -> emitter order used to deadlock
            // with that path. The queue + single drainer preserves serialization without nested locks.
            if (shouldDrain) drain(Set.of());
            return active;
        }

        private void finishReplay(List<RunEventRecord> replay) {
            Set<String> replayedIds = new HashSet<>();
            if (replay != null) {
                for (RunEventRecord record : replay) {
                    if (record == null) continue;
                    if (record.getEventId() != null) replayedIds.add(record.getEventId());
                    if (!send(record)) break;
                }
            }
            if (!active) return;

            // Claim the drain before exposing live mode. An accept racing with this transition can
            // enqueue, but cannot overtake the replay tail or send a replayed event twice.
            if (!draining.compareAndSet(false, true)) {
                throw new IllegalStateException("subscriber drain unexpectedly active during replay");
            }
            synchronized (this) {
                replaying = false;
            }
            drainOwned(replayedIds);
        }

        private void drain(Set<String> skipEventIds) {
            if (!active || !draining.compareAndSet(false, true)) return;
            drainOwned(skipEventIds);
        }

        private void drainOwned(Set<String> skipEventIds) {
            try {
                RunEventRecord queued;
                while (active && (queued = buffered.poll()) != null) {
                    if (queued.getEventId() != null && skipEventIds.contains(queued.getEventId())) continue;
                    if (!send(queued)) break;
                }
            } finally {
                draining.set(false);
            }
            // An event may be enqueued between the last poll and releasing the drain flag.
            // Re-acquire once necessary; CAS still guarantees a single emitter writer.
            boolean live;
            synchronized (this) {
                live = active && !replaying;
            }
            if (live && !buffered.isEmpty()) drain(Set.of());
        }

        private boolean send(RunEventRecord record) {
            if (!active || record == null) return false;
            StringBuilder frame = new StringBuilder();
            if (!blank(record.getEventId())) frame.append("id: ").append(record.getEventId()).append('\n');
            frame.append("event: ").append(record.getEventType()).append('\n');
            frame.append("data: ").append(record.getPayloadJson()).append("\n\n");
            try {
                synchronized (emitter) {
                    if (emitter instanceof RunAwareResponseBodyEmitter runEmitter) {
                        runEmitter.sendRaw(frame.toString());
                    } else {
                        emitter.send(frame.toString());
                    }
                }
                return true;
            } catch (Exception error) {
                active = false;
                log.debug("[RunEvent] subscriber detached runId={}: {}", runId, error.getMessage());
                return false;
            }
        }

        private void complete() {
            synchronized (this) {
                if (!active) return;
                active = false;
            }
            // Completion may enter ResponseBodyEmitter internals; do not nest it under the
            // Subscriber monitor for the same reason as normal sends.
            try {
                if (emitter instanceof RunAwareResponseBodyEmitter runEmitter) {
                    runEmitter.completeRaw();
                } else {
                    emitter.complete();
                }
            } catch (Exception ignored) {
            }
        }
    }
}
