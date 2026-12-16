package edu.labpool;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@EnabledIfEnvironmentVariable(named = "LABPOOL_IT_PASSWORD", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "LABPOOL_DEMO_PASSWORD=fixture-labpool-test-only", "LABPOOL_SCHEDULER_ENABLED=false", "labpool.provider=proxmox",
        "LABPOOL_WORKER_TOKEN=fixture-token-for-the-labpool-worker-integration-test"
})
class WorkerApiIntegrationTest {
    private static final String TOKEN = "fixture-token-for-the-labpool-worker-integration-test";
    private static final String SCHEMA = "labpool_it_worker_" + Long.toUnsignedString(System.nanoTime());

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://127.0.0.1:55432/postgres");
        registry.add("spring.datasource.username", () -> "labpool");
        registry.add("spring.datasource.password", () -> System.getenv("LABPOOL_IT_PASSWORD"));
        registry.add("spring.flyway.schemas", () -> SCHEMA);
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
        var bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        var key = java.util.Base64.getEncoder().encodeToString(bytes);
        registry.add("LABPOOL_KEY_SECRET", () -> key);
    }

    @Autowired LabService labs;
    @Autowired JdbcClient jdbc;
    @Autowired VmJobs jobs;
    @Autowired ServerRegistry servers;
    @LocalServerPort int port;

    @Test
    void authenticatedWorkerReservesAndReusesAVmId() throws Exception {
        long course = jdbc.sql("SELECT course_id FROM courses").query(Long.class).single();
        long pool = poolFor("default");
        long student = jdbc.sql("SELECT user_id FROM app_users WHERE username = 'student1'").query(Long.class).single();
        long otherStudent = jdbc.sql("SELECT user_id FROM app_users WHERE username = 'student2'").query(Long.class).single();
        jdbc.sql("ALTER TABLE assignments ALTER COLUMN assignment_id RESTART WITH 101").update();
        var size = new LabService.Size(1, 1024, 10);
        long lab = labs.request("instructor", course, pool, "Worker API", OffsetDateTime.now().minusHours(1),
                OffsetDateTime.now().plusHours(1), new LabService.Size(2, 2048, 20));
        jdbc.sql("UPDATE labs SET approval_hold_reason = ? WHERE lab_id = ?")
                .params("실습 시작 시각이 지났습니다. 서버 연결이 정상으로 돌아오면 승인할 수 있습니다.", lab).update();
        var review = labs.approvalReview("admin", lab);
        assertEquals("WAITING", review.pool().health());
        assertNull(review.blockedReason());
        assertEquals(Boolean.FALSE, labs.labDetails("instructor", lab).get("approval_held"));
        labs.decide("admin", lab, true);
        assertEquals("APPROVED", labs.findLab(lab, false).status());
        assertTrue(jdbc.sql("SELECT approval_hold_reason IS NULL FROM labs WHERE lab_id = ?")
                .param(lab).query(Boolean.class).single());
        labs.assign("instructor", lab, java.util.List.of(student, otherStudent), size);
        long assignment = assignmentId(lab, student);
        long otherAssignment = assignmentId(lab, otherStudent);
        labs.respond("student1", assignment, true);
        labs.respond("student2", otherAssignment, true);
        assertEquals(Boolean.TRUE, labs.studentAssignments("student1").getFirst().get("worker_unavailable"));
        assertEquals("QUEUED", jdbc.sql("SELECT status FROM vm_jobs WHERE assignment_id = ? AND operation = 'CREATE'")
                .param(assignment).query(String.class).single());
        assertFalse(jdbc.sql("SELECT EXISTS (SELECT 1 FROM vm_instances WHERE assignment_id = ?)")
                .param(assignment).query(Boolean.class).single());

        assertEquals(401, post("/claim", null, "").statusCode());
        assertEquals(401, post("/claim", "wrong-token", "").statusCode());
        assertEquals(204, serverPost("/worker/heartbeat", "default", TOKEN, """
                {"node":"pve","healthy":true,"detail":"ready","storageFreeGib":80,"freeVmids":1,"templates":[]}
                """, 1).statusCode());
        assertEquals(204, post("/claim", TOKEN, "[]").statusCode());
        HttpResponse<String> create;
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Callable<HttpResponse<String>> claim = () -> post("/claim", TOKEN, "[10000]");
            var responses = workers.invokeAll(List.of(claim, claim));
            var first = responses.getFirst().get();
            var second = responses.getLast().get();
            assertEquals(List.of(200, 204), java.util.stream.Stream.of(first, second)
                    .map(HttpResponse::statusCode).sorted().toList());
            create = first.statusCode() == 200 ? first : second;
        }
        assertTrue(create.body().contains("\"vmId\":10000"));
        assertTrue(create.body().contains("ssh-rsa "));
        assertFalse(create.body().contains("PRIVATE KEY"));
        assertEquals(204, post("/claim", TOKEN, "[10000]").statusCode());
        String createPath = "/" + jobId(create.body()) + "/complete";
        String result = """
                {"vmId":10000,"host":"10.90.0.10","port":22,"user":"student",
                 "jumpHost":"jump.labpool.test","jumpPort":22,"jumpUser":"labpool-jump","jumpExec":true}
                """;
        assertEquals(409, post(createPath, TOKEN, result.replace("10000", "10001")).statusCode());
        long firstJob = Long.parseLong(jobId(create.body()));
        String flagPath = "/" + firstJob + "/flag";
        assertEquals(204, post(flagPath, TOKEN, "{\"reason\":\"Lost result\"}").statusCode());
        jobs.requestRecovery(firstJob, false);
        var retried = post("/claim", TOKEN, "[]");
        assertEquals(200, retried.statusCode());
        assertEquals(Long.toString(firstJob), jobId(retried.body()));
        assertTrue(retried.body().contains("\"attempt\":2"));
        assertTrue(retried.body().contains("\"recovering\":true"));
        assertTrue(retried.body().contains("\"vmId\":10000"));
        assertEquals(409, post(flagPath, TOKEN, "{\"reason\":\"Old failure\"}").statusCode());
        assertEquals(409, post(createPath, TOKEN, result).statusCode());
        assertEquals(204, post(createPath, TOKEN, result, 2).statusCode());
        assertEquals("READY", labs.findAssignment(assignment, false).status());
        String ssh = labs.studentAssignments("student1").getFirst().get("ssh_command").toString();
        assertTrue(ssh.contains("-T labpool-jump@jump.labpool.test labpool-connect %h %p"));
        assertTrue(ssh.contains("HostKeyAlias=labpool-assignment-" + assignment));
        assertTrue(ssh.endsWith("student@10.90.0.10"));

        String heartbeat = """
                {"node":"pve","healthy":true,"templates":[],"observedAt":"%s",
                 "vmStates":[{"assignment":%d,"vmId":10000,"state":"STOPPED"}]}
                """.formatted(OffsetDateTime.now(), assignment);
        assertEquals(204, serverPost("/worker/heartbeat", "default", TOKEN, heartbeat, 1).statusCode());
        assertEquals("STOPPED", labs.studentAssignments("student1").getFirst().get("power_state"));
        assertThrows(LabService.Rejected.class, () -> labs.power("student2", assignment, "START", false, false));
        assertThrows(LabService.Rejected.class, () -> labs.power("student1", assignment, "REBOOT", false, false));
        labs.power("student1", assignment, "START", false, false);
        assertThrows(LabService.Rejected.class, () -> labs.power("student1", assignment, "START", false, false));
        assertEquals(204, post("/claim", TOKEN, "[]").statusCode());
        var worker = servers.find("default");
        var start = jobs.claim(worker, List.of(), true).orElseThrow();
        assertEquals("START", start.operation());
        assertEquals(204, post("/" + start.id() + "/complete", TOKEN, "{\"vmId\":10000}").statusCode());
        assertEquals(204, serverPost("/worker/heartbeat", "default", TOKEN, heartbeat, 1).statusCode());
        assertEquals("RUNNING", labs.studentAssignments("student1").getFirst().get("power_state"));
        assertThrows(LabService.Rejected.class, () -> labs.power("student1", assignment, "RESET", false, false));
        labs.power("student1", assignment, "RESET", true, false);
        var reset = jobs.claim(worker, List.of(), true).orElseThrow();
        assertEquals("RESET", reset.operation());
        assertTrue(reset.publicKey().startsWith("ssh-rsa "));
        labs.release("student1", assignment, false);
        assertTrue(jobs.claim(worker, List.of(), true).isEmpty());
        assertEquals(204, post("/" + reset.id() + "/complete", TOKEN, result).statusCode());
        assertTrue(labs.studentAssignments("student1").getFirst().get("ssh_command").toString().contains("-r" + reset.id()));
        assertEquals(204, post("/claim", TOKEN, "[]").statusCode());
        var release = jobs.claim(worker, List.of(), true).orElseThrow();
        assertEquals(reset.id(), release.resetRevision());
        String releasePath = "/" + release.id() + "/complete";
        assertEquals(409, post(releasePath, TOKEN, "{\"vmId\":10001}").statusCode());
        assertEquals("RELEASING", labs.findAssignment(assignment, false).status());
        assertEquals(204, post("/claim", TOKEN, "[10000]").statusCode());
        assertEquals(204, post(releasePath, TOKEN, "{\"vmId\":10000}").statusCode());
        assertEquals("RELEASED", labs.findAssignment(assignment, false).status());

        var next = post("/claim", TOKEN, "[10000]");
        assertEquals(200, next.statusCode());
        assertTrue(next.body().contains("\"assignment\":" + otherAssignment));
        assertEquals(204, post("/" + jobId(next.body()) + "/complete", TOKEN, result).statusCode());
        assertEquals(2, jdbc.sql("SELECT count(*) FROM vm_instances WHERE vmid_domain = 'default' AND external_vm_id = 10000")
                .query(Integer.class).single());
        assertEquals(1, jdbc.sql("SELECT count(*) FROM vm_instances WHERE vmid_domain = 'default' AND external_vm_id = 10000 AND released_at IS NULL")
                .query(Integer.class).single());
    }

    @Test
    void expiredQueuedCreationDoesNotReserveAnIdWhenTheWorkerReturns() throws Exception {
        var server = servers.register("admin", "expired-node", "종료 확인 서버", "",
                new LabService.Size(2, 2048, 20));
        long course = jdbc.sql("SELECT course_id FROM courses").query(Long.class).single();
        long student = jdbc.sql("SELECT user_id FROM app_users WHERE username = 'student1'").query(Long.class).single();
        long assignment = enqueue(course, student, server.code(), null);
        long lab = labs.findAssignment(assignment, false).lab();
        jdbc.sql("UPDATE labs SET ends_at = now() - interval '1 minute' WHERE lab_id = ?").param(lab).update();

        assertEquals(204, serverPost("/worker/jobs/claim", server.code(), server.token(), "[12000]", 1).statusCode());
        assertFalse(jdbc.sql("SELECT EXISTS (SELECT 1 FROM vm_instances WHERE assignment_id = ?)")
                .param(assignment).query(Boolean.class).single());
        labs.startClosing(lab);
        assertEquals("DECLINED", labs.findAssignment(assignment, false).status());
        assertEquals("CANCELLED", jdbc.sql("SELECT status FROM vm_jobs WHERE assignment_id = ? AND operation = 'CREATE'")
                .param(assignment).query(String.class).single());
        assertEquals("CLOSED", labs.findLab(lab, false).status());
    }

    @Test
    void registeredWorkersOnlyHandleOwnJobsAndShareIdsOnlyWithinTheirDomain() throws Exception {
        var size = new LabService.Size(2, 1024, 10);
        var first = servers.register("admin", "first-node", "첫 서버", "cluster-a", size);
        var second = servers.register("admin", "second-node", "둘째 서버", "cluster-b", size);
        var shared = servers.register("admin", "shared-node", "공유 서버", "cluster-a", size);
        String heartbeat = """
                {"node":"pve","healthy":true,"detail":"ready","storageFreeGib":80,"freeVmids":0,
                 "templates":[{"vmid":9000,"name":"Debian"}]}
                """;
        assertEquals(401, serverPost("/worker/heartbeat", second.code(), first.token(), heartbeat, 1).statusCode());
        assertEquals(204, serverPost("/worker/heartbeat", first.code(), first.token(), heartbeat, 1).statusCode());
        assertEquals(204, serverPost("/worker/heartbeat", second.code(), second.token(), heartbeat, 1).statusCode());
        assertEquals(204, serverPost("/worker/heartbeat", shared.code(), shared.token(), heartbeat, 1).statusCode());
        assertTrue(servers.templates().stream().anyMatch(template -> "첫 서버".equals(template.get("server_name"))));
        long course = jdbc.sql("SELECT course_id FROM courses").query(Long.class).single();
        long student = jdbc.sql("SELECT user_id FROM app_users WHERE username='student1'").query(Long.class).single();
        long assignment = enqueue(course, student, first.code(), 9000);
        long other = enqueue(course, student, second.code(), 9000);
        long sameDomain = enqueue(course, student, shared.code(), null);
        jdbc.sql("UPDATE proxmox_servers SET last_seen = now() - interval '3 minutes' WHERE code = ?")
                .param(shared.code()).update();
        var studentDashboard = labs.studentAssignments("student1");
        assertTrue(studentDashboard.stream().anyMatch(row -> Long.valueOf(assignment).equals(row.get("assignment_id"))
                && Boolean.TRUE.equals(row.get("waiting_vmid")) && Boolean.FALSE.equals(row.get("worker_unavailable"))));
        assertTrue(studentDashboard.stream().anyMatch(row -> Long.valueOf(sameDomain).equals(row.get("assignment_id"))
                && Boolean.TRUE.equals(row.get("worker_unavailable"))));
        servers.setAccepting("admin", shared.code(), false);
        assertThrows(LabService.Rejected.class, () -> enqueue(course, student, shared.code(), null));
        var firstClaim = serverPost("/worker/jobs/claim", first.code(), first.token(), "[10000]", 1);
        var secondClaim = serverPost("/worker/jobs/claim", second.code(), second.token(), "[10000]", 1);
        assertEquals(200, firstClaim.statusCode());
        assertEquals(200, secondClaim.statusCode());
        assertTrue(firstClaim.body().contains("\"assignment\":" + assignment));
        assertTrue(firstClaim.body().contains("\"templateVmid\":9000"));
        assertTrue(secondClaim.body().contains("\"assignment\":" + other));
        assertEquals(204, serverPost("/worker/jobs/claim", shared.code(), shared.token(), "[10000]", 1).statusCode());
        assertEquals(200, serverPost("/worker/jobs/claim", shared.code(), shared.token(), "[10001]", 1).statusCode());
        assertTrue(jdbc.sql("SELECT external_vm_id = 10001 FROM vm_instances WHERE assignment_id = ?")
                .param(sameDomain).query(Boolean.class).single());
        String path = "/worker/jobs/" + jobId(firstClaim.body()) + "/complete";
        String result = "{\"vmId\":10000,\"host\":\"10.90.0.10\",\"port\":22,\"user\":\"student\"}";
        assertEquals(409, serverPost(path, second.code(), second.token(), result, 1).statusCode());
        assertEquals(409, serverPost("/worker/jobs/" + jobId(firstClaim.body()) + "/flag",
                second.code(), second.token(), "{\"reason\":\"invalid\"}", 1).statusCode());
        assertEquals("PROVISIONING", labs.findAssignment(assignment, false).status());
        assertEquals(204, serverPost(path, first.code(), first.token(), result, 1).statusCode());
        assertEquals("READY", labs.findAssignment(assignment, false).status());
        assertEquals(401, serverPost("/worker/jobs/claim", first.code(), TOKEN, "[]", 1).statusCode());
        var rotated = servers.rotate("admin", second.code());
        assertEquals(401, serverPost("/worker/heartbeat", second.code(), second.token(), heartbeat, 1).statusCode());
        assertEquals(204, serverPost("/worker/heartbeat", second.code(), rotated.token(), heartbeat, 1).statusCode());
    }

    @Test
    void fourLinkedClonesPerServerLeaveTheNextJobQueuedAndRecoverTheSameReservation() throws Exception {
        var server = servers.register("admin", "parallel-node", "Parallel clones", "",
                new LabService.Size(8, 8192, 80));
        long course = jdbc.sql("SELECT course_id FROM courses WHERE course_code = 'DB101'").query(Long.class).single();
        long student = jdbc.sql("SELECT user_id FROM app_users WHERE username = 'student1'").query(Long.class).single();
        assertEquals(204, serverPost("/worker/heartbeat", server.code(), server.token(), """
                {"node":"pve","healthy":true,"templates":[{"vmid":9000,"name":"Linked"},{"vmid":9001,"name":"Full"}]}
                """, 1).statusCode());
        var linked = List.of(enqueue(course, student, server.code(), null), enqueue(course, student, server.code(), 9000),
                enqueue(course, student, server.code(), 9000), enqueue(course, student, server.code(), 9000),
                enqueue(course, student, server.code(), 9000));
        long full = enqueue(course, student, server.code(), 9001);
        Callable<HttpResponse<String>> claim = () -> serverPost("/worker/jobs/claim", server.code(), server.token(),
                "[10000,10001,10002,10003,10004,10005]", 1,
                Map.of("X-LabPool-Linked-Templates", "9000", "X-LabPool-Default-Template", "9000"));

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            int admitted = 0;
            for (var result : workers.invokeAll(List.of(claim, claim, claim, claim, claim, claim))) {
                var response = result.get();
                if (response.statusCode() == 200) {
                    assertTrue(response.body().contains("\"linkedCreate\":true"));
                    admitted++;
                } else {
                    assertEquals(204, response.statusCode(), response.body());
                }
            }
            assertEquals(4, admitted);
        }
        assertEquals("QUEUED", jdbc.sql("SELECT status FROM vm_jobs WHERE assignment_id = ?")
                .param(linked.getLast()).query(String.class).single());
        assertFalse(jdbc.sql("SELECT EXISTS (SELECT 1 FROM vm_instances WHERE assignment_id = ?)")
                .param(linked.getLast()).query(Boolean.class).single());

        long failed = jdbc.sql("SELECT job_id FROM vm_jobs WHERE assignment_id = ?")
                .param(linked.getFirst()).query(Long.class).single();
        int reserved = jdbc.sql("SELECT external_vm_id FROM vm_instances WHERE assignment_id = ?")
                .param(linked.getFirst()).query(Integer.class).single();
        assertEquals(204, serverPost("/worker/jobs/" + failed + "/flag", server.code(), server.token(),
                "{\"reason\":\"clone failed\"}", 1).statusCode());
        assertEquals("NEEDS_REVIEW", jdbc.sql("SELECT status FROM vm_jobs WHERE job_id = ?")
                .param(failed).query(String.class).single());
        var replacement = claim.call();
        assertEquals(200, replacement.statusCode());
        assertTrue(replacement.body().contains("\"assignment\":" + linked.getLast()));
        jobs.requestRecovery(failed, false, "admin");
        assertEquals(204, claim.call().statusCode());

        var active = jdbc.sql("""
                SELECT j.job_id, v.external_vm_id FROM vm_jobs j JOIN vm_instances v USING (assignment_id)
                WHERE j.assignment_id IN (:assignments) AND j.status = 'RUNNING' ORDER BY j.job_id
                """).param("assignments", linked).query().listOfRows();
        assertEquals(4, active.size());
        var firstFinished = active.getFirst();
        assertEquals(204, serverPost("/worker/jobs/" + firstFinished.get("job_id") + "/complete", server.code(),
                server.token(), createResult(firstFinished.get("external_vm_id")), 1).statusCode());
        var recovered = claim.call();
        assertEquals(200, recovered.statusCode());
        assertEquals(Long.toString(failed), jobId(recovered.body()));
        assertTrue(recovered.body().contains("\"attempt\":2"));
        assertTrue(recovered.body().contains("\"vmId\":" + reserved));
        assertEquals(204, claim.call().statusCode());

        for (var row : active.subList(1, active.size())) {
            assertEquals(204, serverPost("/worker/jobs/" + row.get("job_id") + "/complete", server.code(),
                    server.token(), createResult(row.get("external_vm_id")), 1).statusCode());
        }
        assertEquals(204, claim.call().statusCode());
        assertEquals(204, serverPost("/worker/jobs/" + failed + "/complete", server.code(), server.token(),
                createResult(reserved), 2).statusCode());
        var next = claim.call();
        assertEquals(200, next.statusCode());
        assertTrue(next.body().contains("\"assignment\":" + full));
        assertTrue(next.body().contains("\"linkedCreate\":false"));
    }

    private String createResult(Object vmId) {
        return "{\"vmId\":" + vmId + ",\"host\":\"10.90.0.10\",\"port\":22,\"user\":\"student\"}";
    }

    private long poolFor(String code) {
        return jdbc.sql("SELECT pool_id FROM resource_pools JOIN proxmox_servers USING (server_id) WHERE code = ?")
                .param(code).query(Long.class).single();
    }

    private long enqueue(long course, long student, String code, Integer template) {
        var size = new LabService.Size(1, 1024, 10);
        long lab = labs.request("instructor", course, poolFor(code), "서버 " + code,
                OffsetDateTime.now().minusMinutes(15), OffsetDateTime.now().plusMinutes(30), size, template);
        labs.decide("admin", lab, true);
        labs.assign("instructor", lab, List.of(student), size);
        long id = assignmentId(lab, student);
        labs.respond("student1", id, true);
        return id;
    }

    private long assignmentId(long lab, long student) {
        return jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ? AND student_id = ?")
                .params(lab, student).query(Long.class).single();
    }

    private HttpResponse<String> post(String path, String token, String body) throws Exception {
        return post(path, token, body, 1);
    }

    private HttpResponse<String> post(String path, String token, String body, int attempt) throws Exception {
        return serverPost("/worker/jobs" + path, "default", token, body, attempt);
    }

    private HttpResponse<String> serverPost(String path, String code, String token, String body, int attempt) throws Exception {
        return serverPost(path, code, token, body, attempt, Map.of());
    }

    private HttpResponse<String> serverPost(String path, String code, String token, String body, int attempt,
                                             Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json").header("X-LabPool-Server", code)
                .header("X-LabPool-Attempt", Integer.toString(attempt))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        if (token != null) request.header("Authorization", "Bearer " + token);
        try (var http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private String jobId(String json) {
        var match = Pattern.compile("\"id\"\\s*:\\s*(\\d+)").matcher(json);
        assertTrue(match.find());
        return match.group(1);
    }
}
