package cn.bugstack.ai.domain.agent.service;

import cn.bugstack.ai.domain.agent.model.entity.ExecuteCommandEntity;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

/**
 * Agent 策略调度器接口
 * @author xiaofuge bugstack.cn @小傅哥
 * 2025/9/6 06:54
 */
public interface IAgentDispatchService {

    void dispatch(ExecuteCommandEntity requestParameter, ResponseBodyEmitter emitter) throws Exception;

    /** 兼容内部调用，作用于当前运行。外部请求必须使用下方携带 runId 的重载。 */
    default void finalizeExecute(String sessionId) {}

    /** 引导当前运行。 */
    default void steerExecute(String sessionId, String idea) {}

    default boolean finalizeExecute(String sessionId, String runId) { return false; }

    default boolean steerExecute(String sessionId, String runId, String idea) { return false; }

    /** 取消当前运行。 */
    default void cancelExecute(String sessionId) {}

    /**
     * Compare-and-cancel the exact active run. A stale runId must not cancel a
     * newer run that happens to use the same session.
     */
    default boolean cancelExecute(String sessionId, String runId) {
        return false;
    }

    /** Return the active run in this session, or null when the session is free. */
    default String activeRunId(String sessionId) {
        return null;
    }

    default boolean isSessionBusy(String sessionId) {
        return activeRunId(sessionId) != null;
    }

}
