package cn.bugstack.ai.trigger.background;

import cn.bugstack.ai.domain.agent.adapter.repository.IRunHistoryRepository;
import cn.bugstack.ai.domain.agent.model.entity.ExecuteCommandEntity;
import cn.bugstack.ai.domain.agent.service.IAgentDispatchService;
import cn.bugstack.ai.domain.agent.service.dispatch.RunDispatchConflictException;
import cn.bugstack.ai.domain.agent.service.execute.event.RunAwareResponseBodyEmitter;
import cn.bugstack.ai.domain.agent.service.execute.event.RunEventPublisher;
import cn.bugstack.ai.domain.agent.service.execute.snapshot.RunSnapshot;
import cn.bugstack.ai.domain.agent.service.execute.snapshot.RunSnapshotService;
import cn.bugstack.ai.domain.agent.service.notification.AgentNotification;
import cn.bugstack.ai.domain.agent.service.notification.NotificationCommand;
import cn.bugstack.ai.domain.agent.service.notification.NotificationService;
import cn.bugstack.ai.infrastructure.dao.IAiBackgroundTaskDao;
import cn.bugstack.ai.infrastructure.dao.po.AiBackgroundTask;
import cn.bugstack.ai.infrastructure.dao.po.AiBackgroundTaskExecution;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class BackgroundTaskScheduler {

    private final IAiBackgroundTaskDao dao;
    private final BackgroundTaskService taskService;
    private final IAgentDispatchService dispatchService;
    private final RunEventPublisher runEventPublisher;
    private final ConcurrentHashMap<String, Boolean> evaluating = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private RunSnapshotService runSnapshotService;

    @Autowired(required = false)
    private IRunHistoryRepository runHistory;

    @Autowired(required = false)
    private NotificationService notificationService;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.background-task.starting-grace-seconds:30}")
    private long startingGraceSeconds;

    @Scheduled(fixedDelayString = "${agent.background-task.scan-interval-ms:5000}")
    public void scan() {
        try {
            completeFinishedExecutions();
            for (AiBackgroundTask task : dao.findRunnable(200)) {
                if (evaluating.putIfAbsent(task.getTaskId(), Boolean.TRUE) != null) continue;
                try {
                    if (!"RUNNING".equals(task.getStatus())) evaluate(task);
                } catch (Exception e) {
                    log.warn("[BackgroundTask] evaluate failed taskId={}: {}", task.getTaskId(), e.getMessage());
                    AiBackgroundTask latest = dao.findByTaskId(task.getTaskId());
                    // trigger() 已经落过带 runId 的失败通知时，不要再生成一条无 runId 的重复消息。
                    if (latest == null || !"FAILED".equals(latest.getStatus())) {
                        dao.updateStatus(task.getTaskId(), "FAILED", abbreviate(e.getMessage(), 1000));
                        publishTaskNotification(task, null, "FAILED", e.getMessage());
                    }
                } finally {
                    evaluating.remove(task.getTaskId());
                }
            }
        } catch (Exception e) {
            log.error("[BackgroundTask] scheduler scan failed", e);
        }
    }

    public Map<String, Object> runNow(String taskId, String userId) {
        AiBackgroundTask task = taskService.requireOwned(taskId, userId);
        if (!java.util.List.of("ACTIVE", "PAUSED", "WAITING_SESSION", "FAILED").contains(task.getStatus())) {
            throw new IllegalArgumentException("当前任务状态不能立即运行：" + task.getStatus());
        }
        if (dispatchService.isSessionBusy(task.getSessionId())) {
            throw new IllegalArgumentException("当前会话已有 run，请等待结束后再点立即运行");
        }
        if (!java.util.List.of("ACTIVE", "WAITING_SESSION").contains(task.getStatus())) {
            dao.updateStatus(taskId, "ACTIVE", null);
            task = dao.findByTaskId(taskId);
        }
        trigger(task, "manual run-now");
        return taskService.toView(dao.findByTaskId(taskId));
    }

    private void evaluate(AiBackgroundTask task) {
        switch (task.getTaskType()) {
            case "FILE_CHANGE_STABLE" -> evaluateFile(task);
            case "SCHEDULE_ONCE", "CRON" -> evaluateTime(task);
            default -> {
                String error = "Unsupported task type: " + task.getTaskType();
                dao.updateStatus(task.getTaskId(), "FAILED", error);
                publishTaskNotification(task, null, "FAILED", error);
            }
        }
    }

    private void evaluateFile(AiBackgroundTask task) {
        Map<String, Object> trigger = taskService.trigger(task);
        Path path = Path.of(String.valueOf(trigger.get("path")));
        if (!Files.isRegularFile(path)) {
            String error = "监视文件不存在：" + path;
            dao.updateStatus(task.getTaskId(), "FAILED", error);
            publishTaskNotification(task, null, "FAILED", error);
            return;
        }
        String currentHash = BackgroundTaskService.sha256(path);
        LocalDateTime now = LocalDateTime.now();
        if (currentHash.equals(task.getBaselineHash())) {
            if (task.getLastObservedHash() != null || task.getObservedChangedAt() != null) {
                dao.updateObservation(task.getTaskId(), null, null, now, null);
            }
            return;
        }
        if (!currentHash.equals(task.getLastObservedHash())) {
            dao.updateObservation(task.getTaskId(), currentHash, now, now, null);
            return;
        }
        int quietSeconds = intValue(trigger.get("quiet_seconds"), 120);
        LocalDateTime lastWrite = LocalDateTime.ofInstant(
                fileLastModified(path), ZoneId.systemDefault());
        LocalDateTime stableSince = task.getObservedChangedAt() == null
                ? now : task.getObservedChangedAt();
        if (lastWrite.isAfter(stableSince)) stableSince = lastWrite;
        if (stableSince.plusSeconds(quietSeconds).isAfter(now)) {
            dao.updateObservation(task.getTaskId(), currentHash, task.getObservedChangedAt(), now, null);
            return;
        }
        if (dispatchService.isSessionBusy(task.getSessionId())) {
            dao.updateStatus(task.getTaskId(), "WAITING_SESSION", "会话中已有 run，等待空闲后触发");
            return;
        }
        trigger(task, "file changed and stable for " + quietSeconds + "s");
    }

    private void evaluateTime(AiBackgroundTask task) {
        LocalDateTime due = task.getNextTriggerAt();
        if (due == null || due.isAfter(LocalDateTime.now())) return;
        if (dispatchService.isSessionBusy(task.getSessionId())) {
            dao.updateStatus(task.getTaskId(), "WAITING_SESSION", "会话中已有 run，等待空闲后触发");
            return;
        }
        trigger(task, "scheduled trigger at " + due);
    }

    private void trigger(AiBackgroundTask task, String reason) {
        String runId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime next = null;
        if ("CRON".equals(task.getTaskType())) {
            Map<String, Object> trigger = taskService.trigger(task);
            ZonedDateTime after = ZonedDateTime.now(BackgroundTaskService.zone(trigger));
            next = BackgroundTaskService.schedulerLocal(BackgroundTaskService.nextCron(trigger, after));
        }
        int reserved = dao.markTriggered(task.getTaskId(), "RUNNING", runId, now, next);
        if (reserved != 1) return;

        AiBackgroundTaskExecution execution = AiBackgroundTaskExecution.builder()
                .executionId(UUID.randomUUID().toString())
                .taskId(task.getTaskId())
                .runId(runId)
                .triggerReason(reason)
                .status("STARTING")
                .startedAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        dao.insertExecution(execution);
        ExecuteCommandEntity command = ExecuteCommandEntity.builder()
                .aiAgentId(task.getActionAgentId())
                .message(task.getActionPrompt())
                .images(java.util.List.of())
                .sessionId(task.getSessionId())
                .runId(runId)
                .userId(task.getUserId())
                .tenantId(task.getTenantId())
                .maxStep(task.getMaxStep())
                .planReviewEnabled(false)
                .build();
        RunAwareResponseBodyEmitter emitter =
                new RunAwareResponseBodyEmitter(Long.MAX_VALUE, runId, task.getSessionId(), runEventPublisher);
        try {
            dispatchService.dispatch(command, emitter);
            dao.markExecutionRunning(runId);
            log.info("[BackgroundTask] triggered taskId={} runId={} sessionId={}",
                    task.getTaskId(), runId, task.getSessionId());
        } catch (RunDispatchConflictException e) {
            if (RunDispatchConflictException.Reason.SESSION_BUSY.equals(e.getReason())) {
                String message = abbreviate(e.getMessage(), 1000);
                dao.updateExecution(runId, "SKIPPED", LocalDateTime.now(), message);
                // markTriggered may already have advanced a CRON schedule.
                // Restore the original due time so WAITING_SESSION retries this
                // occurrence as soon as the session becomes free.
                dao.deferTriggered(task.getTaskId(), runId, task.getNextTriggerAt(), message);
                log.info("[BackgroundTask] deferred busy session taskId={} runId={} sessionId={}",
                        task.getTaskId(), runId, task.getSessionId());
                return;
            }
            dao.updateExecution(runId, "FAILED", LocalDateTime.now(), abbreviate(e.getMessage(), 1000));
            dao.updateStatus(task.getTaskId(), "FAILED", abbreviate(e.getMessage(), 1000));
            publishTaskNotification(task, runId, "FAILED", e.getMessage());
            throw e;
        } catch (Exception e) {
            dao.updateExecution(runId, "FAILED", LocalDateTime.now(), abbreviate(e.getMessage(), 1000));
            dao.updateStatus(task.getTaskId(), "FAILED", abbreviate(e.getMessage(), 1000));
            publishTaskNotification(task, runId, "FAILED", e.getMessage());
            throw new IllegalStateException("后台任务触发 run 失败：" + e.getMessage(), e);
        }
    }

    private void completeFinishedExecutions() {
        LocalDateTime now = LocalDateTime.now();
        for (AiBackgroundTaskExecution execution : dao.findInFlightExecutions(200)) {
            String runId = execution.getRunId();
            AiBackgroundTask task = dao.findByTaskId(execution.getTaskId());
            if (task == null) {
                dao.updateExecution(runId, "FAILED", LocalDateTime.now(), "Task no longer exists");
                continue;
            }
            String activeRunId = dispatchService.activeRunId(task.getSessionId());
            if (runId != null && runId.equals(activeRunId)) continue;

            boolean starting = "STARTING".equals(execution.getStatus());
            if (starting && execution.getStartedAt() != null
                    && execution.getStartedAt()
                    .plusSeconds(Math.max(1L, startingGraceSeconds))
                    .isAfter(now)) {
                continue;
            }

            RunSnapshot snapshot = runSnapshotService == null ? null : runSnapshotService.find(runId).orElse(null);
            String status = snapshot == null ? null : snapshot.getStatus();
            String error = snapshot == null ? null : snapshot.getLastError();
            // A missing local worker is not evidence of success. Consult durable, owner-scoped history
            // when the Redis view is absent or still running (including other app instances).
            if (status == null || "RUNNING".equals(status) || "BLOCKED".equals(status)) {
                if (runHistory != null && task.getUserId() != null) {
                    try {
                        var history = runHistory.findOwned(task.getUserId(), runId);
                        if (history.isPresent()) {
                            status = (String) history.get().get("status");
                            error = (String) history.get().get("error");
                            if ("RUNNING".equals(status) || "BLOCKED".equals(status)) continue;
                        }
                    } catch (RuntimeException unavailable) {
                        log.warn("[BackgroundTask] retry history lookup runId={}", runId, unavailable);
                        continue;
                    }
                }
                if (status == null && execution.getStartedAt() != null
                        && execution.getStartedAt().plusSeconds(Math.max(1L, startingGraceSeconds)).isAfter(now)) continue;
            }
            String executionStatus = switch (status == null ? "" : status) {
                case "COMPLETED", "FAILED", "CANCELLED" -> status;
                default -> "FAILED";
            };
            if ("FAILED".equals(executionStatus) && (error == null || error.isBlank())) {
                error = "未确认后台运行成功，请核对运行历史及外部操作结果";
            }
            dao.updateExecution(runId, executionStatus, LocalDateTime.now(), error);
            finishTask(task, runId, executionStatus, error);
        }
    }

    private void finishTask(AiBackgroundTask task, String runId, String executionStatus, String error) {
        if ("CANCELLED".equals(task.getStatus()) || "PAUSED".equals(task.getStatus())) return;
        if (!"COMPLETED".equals(executionStatus)) {
            dao.updateStatus(task.getTaskId(), "FAILED", error);
            publishTaskNotification(task, runId, executionStatus, error);
            return;
        }
        if (Boolean.TRUE.equals(task.getRunOnce())) {
            dao.updateStatus(task.getTaskId(), "COMPLETED", null);
            publishTaskNotification(task, runId, "COMPLETED", null);
            return;
        }
        if ("FILE_CHANGE_STABLE".equals(task.getTaskType())) {
            Map<String, Object> trigger = taskService.trigger(task);
            Path path = Path.of(String.valueOf(trigger.get("path")));
            String baseline = Files.isRegularFile(path) ? BackgroundTaskService.sha256(path) : task.getLastObservedHash();
            dao.resetRecurringFileTask(task.getTaskId(), baseline);
        } else {
            dao.updateStatus(task.getTaskId(), "ACTIVE", null);
        }
        publishTaskNotification(task, runId, "COMPLETED", null);
    }

    private void publishTaskNotification(AiBackgroundTask task, String runId, String executionStatus, String error) {
        if (notificationService == null || task == null || task.getUserId() == null || task.getUserId().isBlank()) return;
        try {
            boolean completed = "COMPLETED".equals(executionStatus);
            String referenceId = runId != null && !runId.isBlank()
                    ? runId
                    : task.getTaskId() + ":" + executionStatus;
            Map<String, Object> metadata = new java.util.LinkedHashMap<>();
            metadata.put("taskId", task.getTaskId());
            metadata.put("taskName", task.getName());
            metadata.put("executionStatus", executionStatus);
            notificationService.publish(NotificationCommand.builder()
                    .notificationId(runId == null || runId.isBlank() ? null
                            : NotificationService.terminalId(task.getUserId(), runId))
                    .userId(task.getUserId())
                    .tenantId(task.getTenantId())
                    .sessionId(task.getSessionId())
                    .runId(runId)
                    .type(completed ? AgentNotification.Type.TASK_COMPLETED : AgentNotification.Type.TASK_FAILED)
                    .referenceId(runId == null || runId.isBlank() ? referenceId : "run-terminal:" + runId)
                    .status(completed ? AgentNotification.Status.TASK_COMPLETED : AgentNotification.Status.TASK_FAILED)
                    .title("后台任务「" + task.getName() + "」" + (completed ? "已完成" : "执行失败"))
                    .summary(completed ? "点击进入会话查看结果"
                            : cn.bugstack.ai.domain.agent.service.notification.RunNotificationProjector.failureSummary(error))
                    .metadata(metadata)
                    .build());
        } catch (Exception e) {
            log.warn("[BackgroundTask] notification failed taskId={} runId={}: {}",
                    task.getTaskId(), runId, e.getMessage());
        }
    }

    private static Instant fileLastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toInstant();
        } catch (Exception e) {
            throw new IllegalArgumentException("无法读取文件修改时间：" + e.getMessage(), e);
        }
    }

    private static int intValue(Object value, int fallback) {
        if (value == null) return fallback;
        if (value instanceof Number number) return number.intValue();
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String abbreviate(String value, int max) {
        if (value == null || value.length() <= max) return value;
        return value.substring(0, max);
    }
}
