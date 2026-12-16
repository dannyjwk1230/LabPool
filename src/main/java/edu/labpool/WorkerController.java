package edu.labpool;

import java.util.List;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name = "labpool.provider", havingValue = "proxmox")
class WorkerController {
    record Failure(String reason) {}

    private final VmJobs jobs;
    private final ServerRegistry servers;
    private final String legacyToken;

    WorkerController(VmJobs jobs, ServerRegistry servers, @Value("${LABPOOL_WORKER_TOKEN:}") String token) {
        if (!token.isEmpty() && token.length() < 32) throw new IllegalArgumentException("LABPOOL_WORKER_TOKEN requires 32 characters");
        this.jobs = jobs;
        this.servers = servers;
        this.legacyToken = token;
    }

    @PostMapping("/worker/jobs/claim")
    ResponseEntity<VmJobs.Job> claim(@RequestHeader(name = "Authorization", defaultValue = "") String auth,
                                     @RequestHeader(name = "X-LabPool-Server", defaultValue = "default") String code,
                                     @RequestHeader(name = "X-LabPool-Power", defaultValue = "0") String power,
                                     @RequestHeader(name = "X-LabPool-Default-Template", defaultValue = "0") int defaultTemplate,
                                     @RequestHeader(name = "X-LabPool-Linked-Templates", defaultValue = "") String linkedTemplates,
                                     @RequestBody(required = false) List<Integer> availableVmIds) {
        var server = authorize(code, auth);
        if (availableVmIds == null || availableVmIds.size() > 1024
                || availableVmIds.stream().anyMatch(id -> id == null || !validVmid(id))
                || defaultTemplate != 0 && !validVmid(defaultTemplate)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return jobs.claim(server, availableVmIds, power.equals("1"), defaultTemplate, linkedTemplateIds(linkedTemplates))
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    private static List<Integer> linkedTemplateIds(String header) {
        if (header.isBlank()) return List.of();
        if (header.length() > 1000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        try {
            var ids = Arrays.stream(header.split(",", -1)).map(String::strip).map(Integer::parseInt).distinct().toList();
            if (ids.size() <= 100 && ids.stream().allMatch(WorkerController::validVmid)) return ids;
        } catch (NumberFormatException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    private static boolean validVmid(int id) {
        return id >= 100 && id <= 999_999_999;
    }

    @PostMapping("/worker/heartbeat")
    ResponseEntity<Void> heartbeat(@RequestHeader(name = "Authorization", defaultValue = "") String auth,
                                   @RequestHeader(name = "X-LabPool-Server", defaultValue = "default") String code,
                                   @RequestBody ServerRegistry.Heartbeat heartbeat) {
        var server = authorize(code, auth);
        try {
            servers.heartbeat(server, heartbeat);
        } catch (LabService.Rejected error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/worker/jobs/{id}/complete")
    ResponseEntity<Void> complete(@RequestHeader(name = "Authorization", defaultValue = "") String auth,
                                  @RequestHeader(name = "X-LabPool-Server", defaultValue = "default") String code,
                                  @RequestHeader(name = "X-LabPool-Attempt", defaultValue = "0") int attempt,
                                  @PathVariable long id, @RequestBody VmJobs.Result result) {
        var server = authorize(code, auth);
        try {
            jobs.complete(id, attempt, result, true, server.id());
        } catch (LabService.Rejected error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/worker/jobs/{id}/flag")
    ResponseEntity<Void> flag(@RequestHeader(name = "Authorization", defaultValue = "") String auth,
                              @RequestHeader(name = "X-LabPool-Server", defaultValue = "default") String code,
                              @RequestHeader(name = "X-LabPool-Attempt", defaultValue = "0") int attempt,
                              @PathVariable long id, @RequestBody(required = false) Failure failure) {
        var server = authorize(code, auth);
        if (attempt < 1 || !jobs.flag(id, attempt,
                failure == null || failure.reason() == null ? "VM 작업 결과를 확인할 수 없습니다." : failure.reason(), server.id())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return ResponseEntity.noContent().build();
    }

    private ServerRegistry.Server authorize(String code, String auth) {
        try {
            var server = servers.find(code);
            if (ServerRegistry.verify(server, auth, legacyToken)) return server;
        } catch (LabService.Rejected missing) {
            // Return the same response for an unknown server and an invalid token.
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
}
