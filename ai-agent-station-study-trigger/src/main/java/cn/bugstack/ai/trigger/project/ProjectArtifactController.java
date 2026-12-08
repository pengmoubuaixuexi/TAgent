package cn.bugstack.ai.trigger.project;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import static cn.bugstack.ai.trigger.project.ProjectSpaceController.ok;
import static cn.bugstack.ai.trigger.project.ProjectSpaceController.user;

@RestController
@RequestMapping("/api/v1/projects/{pid}")
public class ProjectArtifactController {
    private final ProjectArtifactService service;
    ProjectArtifactController(ProjectArtifactService service) { this.service = service; }

    @GetMapping("/artifacts")
    public Object list(Authentication auth, @PathVariable String pid) {
        return ok(service.list(user(auth), pid));
    }

    @GetMapping("/impacts")
    public Object impacts(Authentication auth, @PathVariable String pid, @RequestParam(required = false) String sourceId) {
        return ok(service.impacts(user(auth), pid, sourceId));
    }

    @GetMapping("/artifacts/{aid}")
    public Object document(Authentication auth, @PathVariable String pid, @PathVariable String aid) {
        return ok(service.document(user(auth), pid, aid));
    }

    @PostMapping("/artifacts/{aid}/citations")
    public Object bind(Authentication auth, @PathVariable String pid, @PathVariable String aid,
                       @RequestBody ProjectArtifactService.CitationRequest request) {
        return ok(service.bind(user(auth), pid, aid, request));
    }

    @PostMapping("/artifacts/{aid}/preview")
    public Object preview(Authentication auth, @PathVariable String pid, @PathVariable String aid,
                          @RequestBody ProjectArtifactService.Edit edit) {
        return ok(service.preview(user(auth), pid, aid, edit));
    }

    @PostMapping("/artifacts/{aid}/apply")
    public Object apply(Authentication auth, @PathVariable String pid, @PathVariable String aid,
                        @RequestBody ProjectArtifactService.Edit edit) {
        return ok(service.apply(user(auth), pid, aid, edit));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<?> error(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("code", Integer.toString(e.getStatusCode().value()),
                "info", e.getReason() == null ? "文档操作失败" : e.getReason()));
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<?> denied(SecurityException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code","403","info","当前账号未允许辅助模型调用"));
    }
}
