package cn.bugstack.ai.domain.agent.service.execute.snapshot;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Receipt from a trusted tool. Never populated from model prose or planner arguments. */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FlowOutputRef {
    private String kind;
    private String name;
    private String artifactId;
    private int revision;
    private String language;
    private String resultRef;
    private String preview;
}
