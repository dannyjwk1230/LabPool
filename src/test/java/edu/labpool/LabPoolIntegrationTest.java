package edu.labpool;

import static org.junit.jupiter.api.Assertions.*;

import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@EnabledIfEnvironmentVariable(named = "LABPOOL_IT_PASSWORD", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "LABPOOL_DEMO_PASSWORD=fixture-labpool-test-only", "LABPOOL_SCHEDULER_ENABLED=false", "labpool.provider=mock"
})
class LabPoolIntegrationTest {
    private static final String SCHEMA = "labpool_it_" + Long.toUnsignedString(System.nanoTime());
    private static final String PASSWORD = "fixture-labpool-test-only";
    private static final LabService.Size EACH = new LabService.Size(1, 1024, 10);

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://127.0.0.1:55432/postgres");
        registry.add("spring.datasource.username", () -> "labpool");
        registry.add("spring.datasource.password", () -> System.getenv("LABPOOL_IT_PASSWORD"));
        registry.add("spring.flyway.schemas", () -> SCHEMA);
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
    }

    @Autowired LabService labs;
    @Autowired JdbcClient jdbc;
    @Autowired VmJobs jobs;
    @Autowired CourseDirectory directory;
    @Autowired ServerRegistry servers;
    @Autowired OperationalAlerts alerts;
    @LocalServerPort int port;

    @Test
    void rosterCsvValidatesAllRowsBeforeEnrollingAndImportIsIdempotent() {
        directory.createAccount("admin", "roster.student", "CSV 학생", "STUDENT", "test-only-roster-password");
        long course = course();
        assertThrows(LabService.Rejected.class,
                () -> directory.importRoster("student1", course, csv("username\nroster.student\n"), true));
        assertThrows(LabService.Rejected.class,
                () -> directory.importRoster("instructor", course, csv("username\nroster.student\nmissing.student\n"), true));
        assertFalse(isEnrolled(course, "roster.student"));
        assertThrows(LabService.Rejected.class,
                () -> directory.importRoster("instructor", course, csv("username\nroster.student\nroster.student\n"), true));
        assertTrue(directory.importRoster("instructor", course, csv("\ufeff\"username\"\r\n\"roster.student\"\n"), false).contains("신규 1명"));
        assertFalse(isEnrolled(course, "roster.student"));
        assertTrue(directory.importRoster("instructor", course, csv("username\nroster.student\n"), true).contains("신규 1명"));
        assertTrue(directory.importRoster("instructor", course, csv("username\nroster.student\n"), true).contains("신규 0명"));
        assertTrue(isEnrolled(course, "roster.student"));
    }

    @Test
    void institutionLoginRequiresExplicitMatchingIssuerAndSubject() {
        directory.createAccount("admin", "oidc.student", "기관 학생", "STUDENT", "test-only-institution-password");
        var institution = new InstitutionLogin(jdbc, servers, true, "https://login.example.test");
        assertThrows(OAuth2AuthenticationException.class,
                () -> institution.linkedAccount("https://login.example.test", "campus-user"));
        assertThrows(LabService.Rejected.class, () -> institution.link("student1", "oidc.student", "campus-user"));
        assertThrows(LabService.Rejected.class, () -> institution.link("admin", "admin", "campus-admin"));
        institution.link("admin", "oidc.student", "campus-user");
        assertEquals(new InstitutionLogin.Account("oidc.student", "STUDENT"),
                institution.linkedAccount("https://login.example.test", "campus-user"));
        assertThrows(OAuth2AuthenticationException.class,
                () -> institution.linkedAccount("https://another.example.test", "campus-user"));
    }

    private boolean isEnrolled(long course, String username) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT FROM enrollments e JOIN app_users u ON u.user_id = e.student_id
                  WHERE e.course_id = ? AND u.username = ?)
                """).params(course, username).query(Boolean.class).single();
    }

    private MockMultipartFile csv(String text) {
        return new MockMultipartFile("csv", "roster.csv", "text/csv", text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void completeFlowFromThreeRoleScreens() throws Exception {
        var instructor = login("instructor");
        var admin = login("admin");
        var student = login("student1");
        var otherStudent = login("student2");
        long pool = pool("Web cycle", 2);
        long course = course();
        var now = OffsetDateTime.now(java.time.ZoneId.of("Asia/Seoul")).truncatedTo(ChronoUnit.MINUTES);

        var requested = post(instructor, "/instructor/labs", "/instructor", Map.of(
                "course", course, "pool", pool, "title", "HTTP 실습 흐름", "vcpus", 1,
                "memory", 1024, "disk", 10, "start", now.minusHours(1).toLocalDateTime(),
                "end", now.plusHours(1).toLocalDateTime()));
        assertEquals(302, requested.statusCode());
        long lab = jdbc.sql("SELECT lab_id FROM labs WHERE pool_id = ?").param(pool).query(Long.class).single();
        assertEquals(403, get(student, "/admin").statusCode());
        String approval = "/admin/labs/" + lab;
        assertTrue(get(admin, approval).body().contains("요청 기간의 최소 잔여 자원"));
        assertEquals(302, post(admin, approval + "/decision", approval, Map.of("approve", true)).statusCode());
        String roster = "/instructor/labs/" + lab;
        assertTrue(get(instructor, roster).body().contains("VM 배정"));
        assertEquals(302, post(instructor, roster + "/assign", roster, Map.of(
                "students", student("student1"), "vcpus", 1, "memoryGib", "1.0", "disk", 10)).statusCode());
        long assignment = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ?").param(lab)
                .query(Long.class).single();
        String assignmentPath = "/student/assignments/" + assignment;
        String studentStatus = "/student/assignments/status";
        assertTrue(get(student, "/student").body().contains("HTTP 실습 흐름"));
        assertFalse(get(otherStudent, "/student").body().contains("HTTP 실습 흐름"));
        assertEquals(403, get(instructor, studentStatus).statusCode());
        assertFalse(get(otherStudent, studentStatus).body().contains("HTTP 실습 흐름"));
        assertEquals(302, post(student, assignmentPath + "/decision", "/student", Map.of("accept", true)).statusCode());
        assertTrue(get(student, studentStatus).body().contains("data-state=\"PROVISIONING\""));
        applyMockJob("CREATE", assignment, 7001);
        assertTrue(get(student, "/student").body().contains("사용 가능"));
        var ready = get(student, studentStatus);
        assertEquals(200, ready.statusCode());
        assertTrue(ready.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
        assertTrue(ready.body().contains("data-state=\"READY\""));
        assertTrue(ready.body().contains("1 vCPU · 1.0 GiB · 10 GiB"));
        assertTrue(ready.body().contains("value=\"START\" disabled"));
        assertFalse(ready.body().contains("<!doctype"));
        assertEquals(302, post(student, assignmentPath + "/release", "/student", Map.of()).statusCode());
        applyMockJob("RELEASE", assignment, 7001);
        assertTrue(get(student, "/student").body().contains("반납됨"));
        assertTrue(get(student, studentStatus).body().contains("data-state=\"RELEASED\""));
        assertEquals(1L, ((Number) labs.labs("instructor").stream().filter(row ->
                ((Number) row.get("lab_id")).longValue() == lab).findFirst().orElseThrow().get("free_vcpus")).longValue());
    }

    @Test
    void batchProgressAndOperationalAlertsStayScopedToTheLabAndRole() throws Exception {
        long pool = pool("Batch alerts", 3);
        long course = course();
        var now = OffsetDateTime.now();
        long lab = labs.request("instructor", course, pool, "일괄 배정 점검", now.minusMinutes(1), now.plusMinutes(10), EACH, null, 3);
        labs.decide("admin", lab, true);
        labs.assign("instructor", lab, List.of(student("student1"), student("student2"), student("student3")), EACH, true);

        var instructor = login("instructor");
        var admin = login("admin");
        var student = login("student1");
        String fragment = "/instructor/labs/" + lab + "/progress";
        var queued = get(instructor, fragment);
        assertEquals(200, queued.statusCode());
        assertTrue(queued.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertTrue(queued.body().contains("생성 대기 3대"));
        assertTrue(get(admin, "/admin/labs/" + lab + "/progress").body().contains("준비 완료 0/3대"));
        assertEquals(403, get(student, fragment).statusCode());
        assertEquals(403, get(instructor, "/admin/alerts").statusCode());
        assertEquals(404, get(instructor, "/instructor/labs/99999999/progress").statusCode());
        assertTrue(get(instructor, "/instructor/alerts").body().contains("일괄 배정 점검 · VM 준비 미완료"));
        assertTrue(get(student, "/student/assignments/status").body().contains("실습 종료가 15분 이내입니다"));

        long first = jdbc.sql("SELECT min(assignment_id) FROM assignments WHERE lab_id = ?").param(lab).query(Long.class).single();
        jdbc.sql("UPDATE vm_jobs SET status = 'RUNNING', claimed_at = now() WHERE assignment_id = ?").param(first).update();
        assertTrue(get(instructor, fragment).body().contains("생성 중 1대"));
        jdbc.sql("UPDATE vm_jobs SET status = 'DONE', finished_at = now() WHERE assignment_id = ?").param(first).update();
        labs.setAssignment(first, "READY");
        assertTrue(get(instructor, fragment).body().contains("준비 완료 1/3대"));
        labs.release("student1", first, false);
        jdbc.sql("UPDATE vm_jobs SET created_at = now() - interval '11 minutes' WHERE operation = 'RELEASE' AND assignment_id = ?")
                .param(first).update();
        assertTrue(get(admin, "/admin/alerts").body().contains("VM 회수 지연"));
        var disconnected = servers.register("admin", "batch-alert-server", "배정 점검 서버", "", EACH);
        jdbc.sql("UPDATE proxmox_servers SET last_seen = now() - interval '3 minutes' WHERE code = ?")
                .param(disconnected.code()).update();
        assertTrue(alerts.admin(false).stream().anyMatch(alert -> alert.title().equals("배정 점검 서버 연결 끊김")));
        jdbc.sql("UPDATE vm_jobs SET status = 'DONE' WHERE assignment_id IN (SELECT assignment_id FROM assignments WHERE lab_id = ?)")
                .param(lab).update();
        jdbc.sql("UPDATE assignments SET status = 'RELEASED' WHERE lab_id = ?").param(lab).update();
    }

    @Test
    void approvalReviewAndSubmissionUseTheSameCapacityAndKeepDecisionReasons() throws Exception {
        long pool = pool("Approval review", 1);
        var start = OffsetDateTime.now(java.time.ZoneId.of("Asia/Seoul")).plusHours(1).truncatedTo(ChronoUnit.MINUTES);
        var end = start.plusHours(1);
        long existing = labs.request("instructor", course(), pool, "확정 실습", start, end, EACH);
        long pending = labs.request("instructor", course(), pool, "검토 실습", start, end, EACH);
        labs.decide("admin", existing, true);

        try (var admin = login("admin"); var instructor = login("instructor"); var student = login("student1")) {
            String detail = "/admin/labs/" + pending;
            String decision = detail + "/decision";
            String instructorDetail = "/instructor/labs/" + pending;
            assertEquals(403, get(student, detail).statusCode());
            assertTrue(get(admin, "/admin").body().contains("승인 검토"));
            String review = get(admin, detail).body();
            assertTrue(review.contains("같은 기간의 예약과 회수 중 자원"));
            assertTrue(review.contains("확정 실습"));
            assertTrue(review.contains("부족량은 vCPU 1"));
            assertFalse(get(instructor, instructorDetail).body().contains("확정 실습"));

            var submission = post(instructor, "/instructor/labs", "/instructor", Map.of(
                    "course", course(), "pool", pool, "title", "보존될 신청 초안", "vcpus", 1,
                    "memory", 1024, "disk", 10, "start", start.toLocalDateTime(), "end", end.toLocalDateTime()));
            assertEquals(uri("/instructor#request"),
                    submission.uri().resolve(submission.headers().firstValue("Location").orElseThrow()));
            String requestForm = get(instructor, "/instructor").body();
            assertTrue(requestForm.contains("부족량은 vCPU 1"));
            assertTrue(requestForm.contains("보존될 신청 초안"));
            assertEquals(2L, jdbc.sql("SELECT count(*) FROM labs WHERE pool_id = ?").param(pool).query(Long.class).single());
            assertTrue(labs.request("instructor", course(), pool, "겹치지 않는 실습", end, end.plusHours(1), EACH) > 0);

            assertEquals(302, post(admin, decision, detail, Map.of("approve", true)).statusCode());
            assertTrue(get(instructor, instructorDetail).body().contains("최근 승인 보류 사유"));
            assertTrue(get(admin, "/admin").body().contains("실습 승인 보류"));
            assertEquals("REQUESTED", labs.findLab(pending, false).status());

            assertEquals(302, post(admin, decision, detail, Map.of("approve", false, "reason", " ")).statusCode());
            assertTrue(get(admin, detail).body().contains("반려 사유를 300자 이내로 입력하세요."));
            assertEquals("REQUESTED", labs.findLab(pending, false).status());
            assertEquals(302, post(admin, decision, detail, Map.of("approve", false, "reason", " 시간을 옮겨 주세요. ")).statusCode());
            String rejected = get(instructor, instructorDetail).body();
            assertTrue(rejected.contains("반려 사유"));
            assertTrue(rejected.contains("시간을 옮겨 주세요."));
            assertFalse(rejected.contains("최근 승인 보류 사유"));
            assertEquals("REJECTED", labs.findLab(pending, false).status());
            var events = jdbc.sql("SELECT action, reason FROM audit_events WHERE reference = ? ORDER BY event_id")
                    .param("실습 " + pending).query().listOfRows();
            assertEquals(List.of("LAB_REQUEST", "LAB_APPROVAL_HELD", "LAB_REJECT"),
                    events.stream().map(row -> row.get("action")).toList());
            assertTrue(events.get(1).get("reason").toString().contains("부족량은 vCPU 1"));
            assertEquals("시간을 옮겨 주세요.", events.get(2).get("reason"));

            long expired = labs.request("instructor", course(), pool, "종료 시각 확인", end, end.plusHours(1), EACH);
            jdbc.sql("UPDATE labs SET starts_at = now() - interval '2 hours', ends_at = now() - interval '1 hour' WHERE lab_id = ?")
                    .param(expired).update();
            String expiredDetail = "/admin/labs/" + expired;
            String page = get(admin, expiredDetail).body();
            assertTrue(page.contains("종료 시각이 지난 실습은 승인할 수 없습니다."));
            assertFalse(page.contains("다시 확인 후 승인"));
            assertTrue(page.contains("반려 확정"));
            assertEquals(302, post(admin, expiredDetail + "/decision", expiredDetail, Map.of("approve", true)).statusCode());
            assertEquals("REQUESTED", labs.findLab(expired, false).status());
        }
    }

    @Test
    void instructorCanUseTheirOwnVmWithTheSameCapacityAndOwnershipRules() throws Exception {
        directory.createAccount("admin", "other.instructor", "다른 담당자", "INSTRUCTOR", PASSWORD);
        long instructorId = student("instructor");
        long lab = request(pool("Instructor test pool", 2), "담당자 본인 VM", new LabService.Size(2, 2048, 20));
        assertThrows(LabService.Rejected.class, () -> labs.assign("instructor", lab, List.of(instructorId), EACH));
        labs.decide("admin", lab, true);
        assertThrows(LabService.Rejected.class, () -> labs.assign("instructor", lab, List.of(student("other.instructor")), EACH));
        assertFalse(isEnrolled(course(), "instructor"));

        try (var instructor = login("instructor"); var another = login("other.instructor"); var student = login("student1")) {
            String labPath = "/instructor/labs/" + lab;
            String inbox = "/instructor/assignments";
            assertTrue(get(instructor, labPath).body().contains("data-self-assignment=\"true\""));
            assertEquals(404, get(another, labPath).statusCode());
            assertEquals(403, get(student, inbox).statusCode());
            assertEquals(302, post(instructor, labPath + "/assign", labPath, Map.of(
                    "students", instructorId, "vcpus", 1, "memoryGib", "1.0", "disk", 10)).statusCode());
            long id = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ? AND student_id = ?")
                    .params(lab, instructorId).query(Long.class).single();
            assertThrows(LabService.Rejected.class, () -> labs.assign("instructor", lab, List.of(instructorId), EACH));
            assertThrows(LabService.Rejected.class, () -> labs.assign("instructor", lab,
                    List.of(student("student1"), student("student2")), EACH));
            assertFalse(get(another, inbox).body().contains("담당자 본인 VM"));
            assertFalse(get(student, "/student").body().contains("담당자 본인 VM"));
            String path = inbox + "/" + id;
            assertTrue(get(instructor, inbox + "/status").body().contains(path + "/decision"));
            assertEquals(302, post(another, path + "/decision", inbox, Map.of("accept", true)).statusCode());
            assertEquals("OFFERED", labs.findAssignment(id, false).status());
            assertEquals(302, post(instructor, path + "/decision", inbox, Map.of("accept", true)).statusCode());
            applyMockJob("CREATE", id, 7010);
            assertTrue(get(instructor, inbox + "/status").body().contains(path + "/power"));
            assertEquals(302, post(instructor, path + "/release", inbox, Map.of()).statusCode());
            applyMockJob("RELEASE", id, 7010);
            assertTrue(get(instructor, inbox + "/status").body().contains("data-state=\"RELEASED\""));
        }
    }

    @Test
    void perStudentRequestAndImmediateAssignmentsUseReservedCapacityAndKeepTheRosterConsistent() {
        long course = course();
        directory.createAccount("admin", "manual.student", "개별 등록 학생", "STUDENT", "test-only-roster-password");
        assertThrows(LabService.Rejected.class, () -> directory.addStudent("student1", course, "manual.student"));
        directory.addStudent("instructor", course, " manual.student ");
        long manual = student("manual.student");
        assertTrue(directory.enrolled("instructor", course).stream().anyMatch(row -> row.get("user_id").equals(manual)));
        assertThrows(LabService.Rejected.class, () -> directory.addStudent("instructor", course, "manual.student"));

        long pool = pool("per-student", 2);
        var now = OffsetDateTime.now();
        assertThrows(LabService.Rejected.class, () -> labs.request("instructor", course, pool, "초과 요청",
                now.minusMinutes(1), now.plusHours(1), EACH, null, Integer.MAX_VALUE));
        long lab = labs.request("instructor", course, pool, "일괄 배정", now.minusMinutes(1), now.plusHours(1), EACH, null, 2);
        assertEquals(new LabService.Size(2, 2048, 20), labs.findLab(lab, false).size());
        labs.decide("admin", lab, true);
        var selected = List.of(student("student1"), manual);
        assertThrows(LabService.Rejected.class, () -> labs.assign("instructor", lab,
                List.of(manual, Long.MAX_VALUE), EACH, true));
        assertEquals(0, jdbc.sql("SELECT count(*) FROM assignments WHERE lab_id = ?").param(lab).query(Integer.class).single());
        labs.assign("instructor", lab, selected, EACH, true);
        assertThrows(LabService.Rejected.class, () -> directory.removeStudent("instructor", course, manual));

        long assignment = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ? AND student_id = ?")
                .params(lab, manual).query(Long.class).single();
        assertEquals("PROVISIONING", labs.findAssignment(assignment, false).status());
        for (long student : selected) {
            long id = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ? AND student_id = ?")
                    .params(lab, student).query(Long.class).single();
            labs.release("instructor", id, true, lab);
        }
        directory.removeStudent("instructor", course, manual);
        assertFalse(isEnrolled(course, "manual.student"));
        assertEquals("DECLINED", labs.findAssignment(assignment, false).status());
    }

    @Test
    void concurrentApprovalsCannotOverbookPool() throws Exception {
        long pool = pool("Concurrent approval", 1);
        long left = request(pool, "First", EACH);
        long right = request(pool, "Second", EACH);
        race(() -> labs.decide("admin", left, true), () -> labs.decide("admin", right, true));
        assertEquals(1L, jdbc.sql("SELECT count(*) FROM labs WHERE pool_id = ? AND status = 'APPROVED'")
                .param(pool).query(Long.class).single());
        assertEquals(1L, jdbc.sql("SELECT count(*) FROM labs WHERE pool_id = ? AND approval_hold_reason IS NOT NULL")
                .param(pool).query(Long.class).single());
    }

    @Test
    void administratorCanFilterJobsByStatusAndPageThroughCompletedJobs() throws Exception {
        long lab = request(pool("Admin job history", 1), "상태별 작업 검증", EACH);
        labs.decide("admin", lab, true);
        labs.assign("instructor", lab, List.of(student("student1")), EACH);
        long assignment = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ?")
                .param(lab).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO vm_instances (assignment_id, external_vm_id, released_at)
                VALUES (?, 7654, now())
                """).param(assignment).update();
        try {
            jdbc.sql("""
                    INSERT INTO vm_jobs (assignment_id, operation, status, review_reason)
                    VALUES (?, 'CREATE', 'NEEDS_REVIEW', '응답 확인 필요'), (?, 'RELEASE', 'QUEUED', NULL),
                           (?, 'START', 'RUNNING', NULL), (?, 'RESET', 'CANCELLED', NULL)
                    """).params(assignment, assignment, assignment, assignment).update();
            jdbc.sql("""
                    INSERT INTO vm_jobs (assignment_id, operation, status, finished_at, review_reason)
                    SELECT ?, 'REBOOT', 'DONE', now(), '예전 재처리 사유' FROM generate_series(1, 21)
                    """).param(assignment).update();
            var waiting = jobs.reviewJobs("WAITING_CONNECTION", 1, false);
            assertTrue(waiting.rows().stream().anyMatch(row -> row.assignment() == assignment
                    && row.detail().contains("서버가 연결되면")));
            assertTrue(jobs.reviewJobs("QUEUED", 1, true).rows().stream().anyMatch(row -> row.assignment() == assignment));

            try (var admin = login("admin"); var student = login("student1")) {
                assertEquals(403, get(student, "/admin?jobStatus=DONE").statusCode());
                String done = get(admin, "/admin?jobStatus=DONE&jobPage=1").body();
                assertEquals(20, Pattern.compile("data-job-status=\"DONE\"").matcher(done).results().count());
                assertTrue(done.contains("VM 재부팅"));
                assertTrue(done.contains("7654"));
                assertTrue(done.contains("jobPage=2#review"));
                assertFalse(done.contains("예전 재처리 사유"));
                assertFalse(done.contains("상태 확인 후 재처리"));
                assertTrue(get(admin, "/admin?jobStatus=DONE&jobPage=2").body().contains("2 / "));
                assertTrue(get(admin, "/admin?jobStatus=RUNNING").body().contains("data-job-status=\"RUNNING\""));
                assertTrue(get(admin, "/admin?jobStatus=CANCELLED").body().contains("data-job-status=\"CANCELLED\""));
                String review = get(admin, "/admin?jobStatus=NEEDS_REVIEW").body();
                assertTrue(review.contains("응답 확인 필요"));
                assertTrue(review.contains("상태 확인 후 재처리"));
                assertFalse(review.contains("data-job-status=\"RUNNING\""));
            }
        } finally {
            jdbc.sql("""
                    UPDATE vm_jobs SET status = 'CANCELLED', finished_at = now()
                    WHERE assignment_id = ? AND status IN ('QUEUED', 'RUNNING', 'NEEDS_REVIEW')
                    """).param(assignment).update();
        }
    }

    @Test
    void activityLogFiltersAllHistoryBeforePagingAndResolvesHistoricalJobTargets() throws Exception {
        var korea = ZoneId.of("Asia/Seoul");
        var today = LocalDate.now(korea);
        var recentDate = today.minusDays(1);
        var olderDate = today.minusDays(10);
        var recent = recentDate.atStartOfDay(korea).toOffsetDateTime();
        var older = olderDate.atTime(23, 59, 59).atZone(korea).toOffsetDateTime();
        String actor = "audit.fixture";
        String title = "전체 이력 실습";
        long lab = request(pool("Activity log history", 1), title, EACH);
        labs.decide("admin", lab, true);
        labs.assign("instructor", lab, List.of(student("student1")), EACH);
        long assignment = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ?")
                .param(lab).query(Long.class).single();
        long job = jdbc.sql("""
                INSERT INTO vm_jobs (assignment_id, operation, status, finished_at)
                VALUES (?, 'RELEASE', 'DONE', ?) RETURNING job_id
                """).params(assignment, older).query(Long.class).single();
        var recentIds = jdbc.sql("""
                INSERT INTO audit_events (occurred_at, actor, action, reference)
                SELECT ?, ?, 'LAB_REQUEST', ? FROM generate_series(1, 23) RETURNING event_id
                """).params(recent, actor, "실습 " + lab).query(Long.class).list();
        long olderId = jdbc.sql("""
                INSERT INTO audit_events (occurred_at, actor, action, reference)
                VALUES (?, ?, 'VM_RELEASE', ?) RETURNING event_id
                """).params(older, actor, "작업 " + job).query(Long.class).single();
        long namedLikeId = request(pool("Audit title collision", 1), "실습 " + lab, EACH);
        long titleMatch = jdbc.sql("""
                INSERT INTO audit_events (occurred_at, actor, action, reference)
                VALUES (?, 'audit.alias', 'LAB_REQUEST', ?) RETURNING event_id
                """).params(older, "실습 " + namedLikeId).query(Long.class).single();

        try (var admin = login("admin"); var instructor = login("instructor")) {
            String filteredByActor = "auditActor=" + encode("AUDIT.FIXTURE");
            String first = get(admin, "/admin?" + filteredByActor).body();
            assertTrue(first.contains("검색 결과 23건"));
            var pageRows = Pattern.compile("data-audit-event=\"([0-9]+)\"").matcher(first).results()
                    .map(row -> Long.parseLong(row.group(1))).toList();
            assertEquals(recentIds.reversed().subList(0, 20), pageRows);
            assertTrue(first.contains("auditPage=2#audit"));
            String second = get(admin, "/admin?" + filteredByActor + "&auditPage=2").body();
            assertEquals(3, Pattern.compile("data-audit-event=\"").matcher(second).results().count());

            String all = get(admin, "/admin?" + filteredByActor + "&auditPeriod=ALL&auditPage=2").body();
            assertTrue(all.contains("검색 결과 24건"));
            assertTrue(all.contains("data-audit-event=\"" + olderId + "\""));
            String target = "/admin/audit/fragment?" + filteredByActor + "&auditPeriod=ALL&auditAction=VM_RELEASE&auditTarget=";
            for (String text : List.of(title, "실습 " + lab, "배정 " + assignment, "작업 " + job)) {
                var result = get(admin, target + encode(text));
                assertEquals(200, result.statusCode());
                assertTrue(result.body().contains("검색 결과 1건"));
                assertTrue(result.body().contains("data-audit-event=\"" + olderId + "\""));
                assertFalse(result.body().contains("data-dashboard-default"));
            }
            assertTrue(get(admin, target + encode("실습 " + lab + "0")).body().contains("조건에 맞는 활동 기록이 없습니다."));
            assertTrue(get(admin, target + encode("%")).body().contains("조건에 맞는 활동 기록이 없습니다."));
            String titleLookup = "/admin/audit/fragment?auditPeriod=ALL&auditActor=audit.alias&auditTarget=" + encode("실습 " + lab);
            assertTrue(get(admin, titleLookup).body().contains("data-audit-event=\"" + titleMatch + "\""));
            assertEquals(403, get(instructor, target + encode(title)).statusCode());
            assertEquals(403, get(instructor, "/admin/jobs/fragment?jobStatus=DONE").statusCode());
            String custom = get(admin, "/admin?" + filteredByActor + "&auditPeriod=CUSTOM&auditFrom=" + olderDate
                    + "&auditTo=" + olderDate).body();
            assertTrue(custom.contains("검색 결과 1건"));
            assertTrue(custom.contains("data-audit-event=\"" + olderId + "\""));
            assertTrue(get(admin, "/admin?auditPeriod=CUSTOM&auditFrom=" + today + "&auditTo=" + olderDate).body()
                    .contains("종료일을 시작일과 같거나 이후로 선택하세요."));
        }
    }

    @Test
    void adjacentReservationsDoNotDoubleCount() {
        long pool = pool("Half open", 2);
        var start = OffsetDateTime.now().plusHours(1).truncatedTo(ChronoUnit.SECONDS);
        long morning = labs.request("instructor", course(), pool, "Morning", start, start.plusHours(1), EACH);
        long afternoon = labs.request("instructor", course(), pool, "Afternoon", start.plusHours(1), start.plusHours(2), EACH);
        long spanning = labs.request("instructor", course(), pool, "Spanning", start, start.plusHours(2), EACH);
        for (long lab : List.of(morning, afternoon, spanning)) labs.decide("admin", lab, true);
        assertEquals("APPROVED", labs.findLab(spanning, false).status());
    }

    @Test
    void concurrentAssignmentsCannotUseTheSameCapacity() throws Exception {
        long lab = request(pool("Concurrent assignment", 1), "Last unit", EACH);
        labs.decide("admin", lab, true);
        long first = student("student1");
        long second = student("student2");
        race(() -> labs.assign("instructor", lab, List.of(first), EACH),
                () -> labs.assign("instructor", lab, List.of(second), EACH));
        assertEquals(1L, assignments(lab));
    }

    @Test
    void secondInsertFailureRollsBackFirstAssignment() {
        long lab = request(pool("Rollback", 2), "All or nothing", new LabService.Size(2, 2048, 20));
        labs.decide("admin", lab, true);
        assertThrows(LabService.Rejected.class, () -> labs.assign("instructor", lab,
                List.of(student("student1"), Long.MAX_VALUE), EACH));
        assertEquals(0L, assignments(lab));
        labs.assign("instructor", lab, List.of(student("student1"), student("student2")), EACH);
        assertEquals(2L, assignments(lab));
    }

    @Test
    void invalidUnitsAndWrongActorAreRejected() {
        long pool = pool("Invalid input", 1);
        assertThrows(LabService.Rejected.class, () -> request(pool, "Wrong units", new LabService.Size(1, 1000, 10)));
        long lab = request(pool, "Authorization", EACH);
        assertThrows(LabService.Rejected.class, () -> labs.decide("student1", lab, true));
        assertEquals("REQUESTED", labs.findLab(lab, false).status());
    }

    @Test
    void failedReleaseRetainsCapacityAndOnlyAnAdminCanRetry() throws Exception {
        long lab = request(pool("Unconfirmed release", 1), "Release guard", EACH);
        labs.decide("admin", lab, true);
        labs.assign("instructor", lab, List.of(student("student1")), EACH);
        long id = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ?").param(lab).query(Long.class).single();
        labs.respond("student1", id, true);
        applyMockJob("CREATE", id, 7002);
        labs.release("student1", id, false);
        var job = jobs.claim().orElseThrow();
        assertEquals(id, job.assignment());
        assertTrue(jobs.flag(job.id(), job.attempt(), "Test VM response was lost"));
        assertThrows(LabService.Rejected.class, () -> labs.assign("instructor", lab, List.of(student("student2")), EACH));
        assertEquals("RELEASING", labs.findAssignment(id, false).status());
        String recoveryPath = "/admin/vm-jobs/" + job.id() + "/recover";
        try (var pupil = login("student1"); var admin = login("admin")) {
            assertEquals(403, post(pupil, recoveryPath, "/student", Map.of()).statusCode());
            assertTrue(get(admin, "/admin").body().contains("Test VM response was lost"));
            assertEquals(302, post(admin, recoveryPath, "/admin", Map.of()).statusCode());
        }
        applyMockJob("RELEASE", id, 7002);
        assertEquals("RELEASED", labs.findAssignment(id, false).status());
    }

    @Test
    void adminCanReclaimAnIndividualVmAndCapacityReturnsAfterDeletion() throws Exception {
        long pool = pool("Admin reclaim", 1);
        long lab = request(pool, "Managed allocation", EACH);
        long unrelatedLab = request(pool, "Different allocation", EACH);
        labs.decide("admin", lab, true);
        labs.assign("instructor", lab, List.of(student("student1")), EACH);
        long id = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ?").param(lab).query(Long.class).single();
        labs.respond("student1", id, true);
        applyMockJob("CREATE", id, 7004);

        String roster = "/admin/labs/" + lab;
        String release = roster + "/assignments/" + id + "/release";
        try (var instructor = login("instructor"); var admin = login("admin")) {
            assertEquals(403, get(instructor, roster).statusCode());
            assertEquals(403, post(instructor, release, "/instructor", Map.of()).statusCode());
            assertTrue(get(admin, "/admin").body().contains("href=\"" + roster + "\""));
            var page = get(admin, roster);
            assertEquals(200, page.statusCode(), page.body());
            assertTrue(page.body().contains("action=\"" + release + "\""));
            assertThrows(LabService.Rejected.class, () -> labs.cancelAssignment("admin", unrelatedLab, id));
            assertEquals(302, post(admin, release, roster, Map.of()).statusCode());
        }
        assertEquals("RELEASING", labs.findAssignment(id, false).status());
        assertThrows(LabService.Rejected.class, () -> labs.assign("instructor", lab, List.of(student("student2")), EACH));
        applyMockJob("RELEASE", id, 7004);
        labs.assign("instructor", lab, List.of(student("student2")), EACH);
        assertEquals("APPROVED", labs.findLab(lab, false).status());
    }

    @Test
    void adminLabCancellationStopsQueuedVmsAndWaitsForClaimedVmsToBeReclaimed() throws Exception {
        long pool = pool("Admin lab cancellation", 2);
        var size = new LabService.Size(2, 2048, 20);
        long lab = request(pool, "Cancelled class", size);
        long replacement = request(pool, "Replacement class", size);
        labs.decide("admin", lab, true);
        labs.assign("instructor", lab, List.of(student("student1"), student("student2")), EACH);
        long first = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ? AND student_id = ?")
                .params(lab, student("student1")).query(Long.class).single();
        long second = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ? AND student_id = ?")
                .params(lab, student("student2")).query(Long.class).single();
        labs.respond("student1", first, true);
        labs.respond("student2", second, true);
        var running = jobs.claim().orElseThrow();
        assertEquals(first, running.assignment());

        String roster = "/admin/labs/" + lab;
        try (var admin = login("admin")) {
            assertEquals(302, post(admin, roster + "/cancel", roster, Map.of()).statusCode());
            assertTrue(get(admin, roster).body().contains("취소 처리 중"));
        }
        assertEquals("CLOSING", labs.findLab(lab, false).status());
        assertEquals("RELEASING", labs.findAssignment(first, false).status());
        assertEquals("DECLINED", labs.findAssignment(second, false).status());
        assertEquals("CANCELLED", jdbc.sql("SELECT status FROM vm_jobs WHERE assignment_id = ? AND operation = 'CREATE'")
                .param(second).query(String.class).single());
        assertTrue(jobs.claim().isEmpty());
        assertThrows(LabService.Rejected.class, () -> labs.decide("admin", replacement, true));

        jobs.complete(running.id(), running.attempt(), new VmJobs.Result(7005, null, null, null), false);
        assertEquals("RELEASING", labs.findAssignment(first, false).status());
        applyMockJob("RELEASE", first, 7005);
        assertEquals("CLOSED", labs.findLab(lab, false).status());
        labs.decide("admin", replacement, true);
        assertEquals("APPROVED", labs.findLab(replacement, false).status());
    }

    @Test
    void onlyTheAssignedStudentCanDecryptTheirPem() {
        long lab = request(pool("Student key access", 1), "Private key", EACH);
        labs.decide("admin", lab, true);
        labs.assign("instructor", lab, List.of(student("student1")), EACH);
        long id = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ?").param(lab).query(Long.class).single();
        byte[] fixtureKey = new byte[32];
        new java.security.SecureRandom().nextBytes(fixtureKey);
        var keys = new SshKeys(jdbc, "proxmox", java.util.Base64.getEncoder().encodeToString(fixtureKey));
        assertTrue(keys.issue(id).startsWith("ssh-rsa "));
        assertThrows(LabService.Rejected.class, () -> keys.download(id, "student1"));
        labs.setAssignment(id, "READY");
        assertThrows(LabService.Rejected.class, () -> keys.download(id, "student2"));
        assertTrue(new String(keys.download(id, "student1"), StandardCharsets.US_ASCII).startsWith("-----BEGIN PRIVATE KEY-----"));
        byte[] stored = jdbc.sql("SELECT encrypted_pem FROM assignment_keys WHERE assignment_id = ?")
                .param(id).query(byte[].class).single();
        assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains("BEGIN PRIVATE KEY"));
    }

    @Test
    void expiryClosesTheLabAfterVmRelease() {
        long lab = request(pool("Expiry", 1), "Ends after accepting", EACH);
        labs.decide("admin", lab, true);
        labs.assign("instructor", lab, List.of(student("student1")), EACH);
        long id = jdbc.sql("SELECT assignment_id FROM assignments WHERE lab_id = ?").param(lab).query(Long.class).single();
        labs.respond("student1", id, true);
        applyMockJob("CREATE", id, 7003);
        jdbc.sql("UPDATE labs SET ends_at = now() - interval '1 second' WHERE lab_id = ?").param(lab).update();
        labs.startClosing(lab);
        assertEquals("CLOSING", labs.findLab(lab, false).status());
        applyMockJob("RELEASE", id, 7003);
        assertEquals("CLOSED", labs.findLab(lab, false).status());
    }

    private void applyMockJob(String operation, long assignment, int vmId) {
        var job = jobs.claim().orElseThrow();
        assertEquals(operation, job.operation());
        assertEquals(assignment, job.assignment());
        var result = new VmJobs.Result(vmId, null, null, null);
        jobs.complete(job.id(), job.attempt(), result, false);
        jobs.complete(job.id(), job.attempt(), result, false);
    }

    private long pool(String name, int cpus) {
        return jdbc.sql("""
                INSERT INTO resource_pools (pool_name, vcpu_capacity, memory_capacity_mib, disk_capacity_gib,
                    vcpu_step, memory_step_mib, disk_step_gib) VALUES (?, ?, 4096, 40, 1, 1024, 5) RETURNING pool_id
                """).params(name, cpus).query(Long.class).single();
    }

    private long request(long pool, String title, LabService.Size size) {
        return labs.request("instructor", course(), pool, title, OffsetDateTime.now().minusHours(1),
                OffsetDateTime.now().plusHours(1), size);
    }

    private long course() { return jdbc.sql("SELECT course_id FROM courses WHERE course_code = 'DB101'").query(Long.class).single(); }
    private long student(String name) { return jdbc.sql("SELECT user_id FROM app_users WHERE username = ?").param(name).query(Long.class).single(); }
    private long assignments(long lab) { return jdbc.sql("SELECT count(*) FROM assignments WHERE lab_id = ?").param(lab).query(Long.class).single(); }

    private void race(Runnable first, Runnable second) throws Exception {
        var start = new CyclicBarrier(2);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var left = threads.submit(contender(first, start));
            var right = threads.submit(contender(second, start));
            assertNotEquals(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
        }
    }

    private Callable<Boolean> contender(Runnable action, CyclicBarrier start) {
        return () -> {
            start.await(5, TimeUnit.SECONDS);
            try { action.run(); return true; }
            catch (LabService.Rejected expected) { return false; }
        };
    }

    private HttpClient login(String username) throws Exception {
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        assertEquals(302, post(client, "/login", "/login", Map.of("username", username, "password", PASSWORD)).statusCode());
        assertEquals(302, get(client, "/").statusCode());
        return client;
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(HttpClient client, String path, String form, Map<String, ?> values) throws Exception {
        var page = get(client, form);
        assertEquals(200, page.statusCode(), page.body());
        var csrf = Pattern.compile("<input\\b(?=[^>]*\\bname=\"_csrf\")(?=[^>]*\\bvalue=\"([^\"]+)\")[^>]*>").matcher(page.body());
        assertTrue(csrf.find(), "Missing form CSRF token for " + form);
        String encoded = values.entrySet().stream().map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
                .collect(Collectors.joining("&", "_csrf=" + encode(csrf.group(1)) + "&", ""));
        return client.send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encoded)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + path); }
    private String encode(Object value) { return URLEncoder.encode(value.toString(), StandardCharsets.UTF_8); }
}
