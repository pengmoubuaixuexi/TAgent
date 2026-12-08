package cn.bugstack.ai.trigger.project;

import cn.bugstack.ai.infrastructure.adapter.repository.attachment.ChatFileService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping(value = "/api/v1/projects", produces = MediaType.APPLICATION_JSON_VALUE)
public class ProjectSpaceController {
    private final ProjectSpaceService projects;

    public ProjectSpaceController(ProjectSpaceService projects) {
        this.projects = projects;
    }

    public record ProjectInput(String name) {}
    public record SessionInput(String sessionId) {}
    public record Result(String code, String info, Object data) {}

    static String user(Authentication auth) {
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
        return auth.getName();
    }

    static Result ok(Object data) {
        return new Result("0000", "成功", data);
    }

    @GetMapping
    public Result list(Authentication auth) {
        return ok(projects.list(user(auth)));
    }

    @PostMapping
    public Result create(Authentication auth, @RequestBody ProjectInput body) {
        return ok(projects.create(user(auth), body.name()));
    }

    @GetMapping("/for-session/{sessionId}")
    public Result forSession(Authentication auth, @PathVariable String sessionId) {
        return ok(projects.forSession(user(auth), sessionId));
    }

    @GetMapping("/{id}")
    public Result detail(Authentication auth, @PathVariable String id) {
        return ok(projects.detail(user(auth), id));
    }

    @DeleteMapping("/{id}")
    public Result delete(Authentication auth, @PathVariable String id) {
        projects.deleteProject(user(auth), id);
        return ok(true);
    }

    @PostMapping("/{id}/sessions")
    public Result attachSession(Authentication auth, @PathVariable String id,
                                @RequestBody(required = false) SessionInput body) {
        return ok(projects.attachSession(user(auth), id, body == null ? null : body.sessionId()));
    }

    @PostMapping("/{id}/sources")
    public Result upload(Authentication auth, @PathVariable String id, @RequestParam("file") MultipartFile file) {
        return ok(projects.addSource(user(auth), id, file));
    }

    @PostMapping("/{id}/sources/{sourceId}/versions")
    public Result replace(Authentication auth, @PathVariable String id, @PathVariable String sourceId,
                          @RequestParam int expectedVersion, @RequestParam("file") MultipartFile file) {
        return ok(projects.replaceSource(user(auth), id, sourceId, expectedVersion, file));
    }

    @GetMapping("/{id}/sources/{sourceId}/versions")
    public Result versions(Authentication auth, @PathVariable String id, @PathVariable String sourceId) {
        return ok(projects.versions(user(auth), id, sourceId));
    }

    @GetMapping("/{id}/sources/{sourceId}/versions/{version}")
    public Result read(Authentication auth, @PathVariable String id, @PathVariable String sourceId,
                       @PathVariable int version) {
        return ok(projects.sourceVersion(user(auth), id, sourceId, version));
    }

    @PostMapping("/{id}/sources/{sourceId}/attachments")
    public Result copy(Authentication auth, @PathVariable String id, @PathVariable String sourceId,
                       @RequestParam(defaultValue = "0") int version) {
        return ok(projects.copyAttachment(user(auth), id, sourceId, version));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Result> rejected(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode())
                .body(new Result(String.valueOf(failure.getStatusCode().value()), failure.getReason(), null));
    }

    @ExceptionHandler(ChatFileService.Rejected.class)
    public ResponseEntity<Result> rejectedAttachment(ChatFileService.Rejected failure) {
        return ResponseEntity.badRequest().body(new Result("400", failure.getMessage(), null));
    }
}
