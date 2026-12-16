package edu.labpool;

import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.security.Principal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
class PortalController {
    record LabDraft(long course, long pool, String title, LocalDateTime start, LocalDateTime end,
                    int vcpus, BigDecimal memoryGib, int disk, Integer templateVmid, Integer participants) {}

    enum BatchStage {
        READY("준비 완료", "green"), CREATING("생성 중", "indigo"), QUEUED("생성 대기", "neutral"),
        CONNECTION("서버 연결 대기", "orange"), OFFERED("수락 대기", "neutral"),
        REVIEW("확인 필요", "red"), RELEASING("회수 중", "orange");

        private final String label;
        private final String tone;

        BatchStage(String label, String tone) {
            this.label = label;
            this.tone = tone;
        }

        public String label() { return label; }
        public String tone() { return tone; }
    }

    record BatchCount(BatchStage stage, long count) {}

    private static final ZoneId KOREA = ZoneId.of("Asia/Seoul");
    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("REQUESTED", "승인 대기"), Map.entry("APPROVED", "승인됨"),
            Map.entry("REJECTED", "반려됨"), Map.entry("CLOSING", "종료 처리 중"), Map.entry("CLOSED", "종료"),
            Map.entry("OFFERED", "수락 대기"), Map.entry("PROVISIONING", "준비 중"), Map.entry("READY", "사용 가능"),
            Map.entry("DECLINED", "취소됨"), Map.entry("RELEASING", "회수 중"), Map.entry("RELEASED", "반납됨"),
            Map.entry("WAITING", "첫 연결 대기"), Map.entry("OFFLINE", "응답 없음"),
            Map.entry("ONLINE", "정상"), Map.entry("DEGRADED", "점검 필요"),
            Map.entry("SERVER_REGISTER", "서버 등록"), Map.entry("SERVER_ROTATE_TOKEN", "서버 토큰 재발급"),
            Map.entry("SERVER_RESUME", "서버 신규 배정 재개"), Map.entry("SERVER_PAUSE", "서버 신규 배정 중지"),
            Map.entry("ACCOUNT_CREATE", "계정 등록"), Map.entry("COURSE_CREATE", "수업 등록"),
            Map.entry("ROSTER_IMPORT", "수강생 명단 등록"), Map.entry("LAB_REQUEST", "실습 요청"),
            Map.entry("ROSTER_ADD", "수강생 추가"), Map.entry("ROSTER_REMOVE", "수강생 삭제"),
            Map.entry("LAB_APPROVE", "실습 승인"), Map.entry("LAB_REJECT", "실습 반려"),
            Map.entry("LAB_APPROVAL_HELD", "실습 승인 보류"),
            Map.entry("LAB_CANCEL", "실습 취소"), Map.entry("STUDENT_ASSIGN", "VM 배정"),
            Map.entry("ASSIGNMENT_CANCEL", "배정 취소"), Map.entry("VM_CREATE", "VM 준비 결과 저장"),
            Map.entry("VM_POWER_REQUEST", "VM 제어 요청"), Map.entry("VM_START", "VM 시작"),
            Map.entry("VM_REBOOT", "VM 재부팅"), Map.entry("VM_RESET", "VM 초기화"),
            Map.entry("START", "시작"), Map.entry("REBOOT", "재부팅"), Map.entry("RESET", "초기화"),
            Map.entry("CREATE", "생성"), Map.entry("RELEASE", "회수"),
            Map.entry("VM_RELEASE", "VM 회수 결과 저장"), Map.entry("VM_RECOVER", "VM 재처리 요청"),
            Map.entry("VM_REVIEW", "VM 작업 검토 전환"), Map.entry("ACCOUNT_SSO_LINK", "기관 계정 연동"));
    private static final Map<String, String> AUDIT_TONES = Map.ofEntries(
            Map.entry("LAB_APPROVE", "green"), Map.entry("SERVER_RESUME", "green"),
            Map.entry("VM_CREATE", "indigo"), Map.entry("STUDENT_ASSIGN", "indigo"),
            Map.entry("SERVER_REGISTER", "indigo"), Map.entry("ACCOUNT_CREATE", "indigo"),
            Map.entry("COURSE_CREATE", "indigo"), Map.entry("ROSTER_IMPORT", "indigo"), Map.entry("ROSTER_ADD", "indigo"),
            Map.entry("LAB_REJECT", "red"), Map.entry("LAB_CANCEL", "red"),
            Map.entry("ASSIGNMENT_CANCEL", "red"), Map.entry("ROSTER_REMOVE", "red"),
            Map.entry("LAB_APPROVAL_HELD", "orange"), Map.entry("VM_RELEASE", "orange"), Map.entry("VM_RESET", "orange"));

    private final LabService labs;
    private final VmJobs jobs;
    private final SshKeys keys;
    private final ServerRegistry servers;
    private final AuditLog auditLog;
    private final CourseDirectory directory;
    private final InstitutionLogin institutionLogin;
    private final OperationalAlerts alerts;
    private final boolean mock;

    PortalController(LabService labs, VmJobs jobs, SshKeys keys, ServerRegistry servers, AuditLog auditLog, CourseDirectory directory,
                     InstitutionLogin institutionLogin, OperationalAlerts alerts,
                     @Value("${labpool.provider}") String provider) {
        this.labs = labs;
        this.jobs = jobs;
        this.keys = keys;
        this.servers = servers;
        this.auditLog = auditLog;
        this.directory = directory;
        this.institutionLogin = institutionLogin;
        this.alerts = alerts;
        this.mock = provider.equals("mock");
    }

    @GetMapping("/")
    String home(Authentication authentication) {
        return "redirect:" + switch (authentication.getAuthorities().iterator().next().getAuthority()) {
            case "ROLE_ADMIN" -> "/admin";
            case "ROLE_INSTRUCTOR" -> "/instructor";
            default -> "/student";
        };
    }

    @GetMapping("/login")
    String login(Model model) {
        model.addAttribute("institutionLogin", institutionLogin.enabled());
        return "login";
    }

    @GetMapping("/admin")
    String admin(Model model, @RequestParam(defaultValue = "ALL") String jobStatus,
                 @RequestParam(defaultValue = "1") long jobPage,
                 @ModelAttribute("auditQuery") AuditLog.Query auditQuery) {
        var allLabs = labs.labs("");
        var allServers = servers.list();
        model.addAttribute("labs", allLabs);
        model.addAttribute("pendingApprovals", allLabs.stream().filter(lab -> "REQUESTED".equals(lab.get("status"))).count());
        model.addAttribute("servers", allServers);
        model.addAttribute("jobCounts", jobs.summary());
        model.addAttribute("pools", labs.pools());
        model.addAttribute("review", jobs.reviewJobs(jobStatus, jobPage, mock));
        model.addAttribute("audit", auditLog.search(auditQuery));
        model.addAttribute("auditTones", AUDIT_TONES);
        model.addAttribute("instructors", directory.instructors());
        model.addAttribute("managedCourses", directory.courses());
        model.addAttribute("institutionLogin", institutionLogin.enabled());
        model.addAttribute("operationalAlerts", alerts.admin(mock));
        return dashboard(model, "admin", "실습 관리");
    }

    @GetMapping("/admin/alerts")
    String adminAlerts(Model model, HttpServletResponse response) {
        response.setHeader("Cache-Control", CacheControl.noStore().getHeaderValue());
        model.addAttribute("operationalAlerts", alerts.admin(mock));
        return "dashboard :: operationalAlerts";
    }

    @GetMapping("/admin/jobs/fragment")
    String adminJobsPanel(Model model, @RequestParam(defaultValue = "ALL") String jobStatus,
                          @RequestParam(defaultValue = "1") long jobPage) {
        model.addAttribute("review", jobs.reviewJobs(jobStatus, jobPage, mock));
        model.addAttribute("labels", LABELS);
        return "dashboard :: workReviewPanel";
    }

    @GetMapping("/admin/audit/fragment")
    String adminAuditPanel(Model model, @ModelAttribute("auditQuery") AuditLog.Query auditQuery) {
        model.addAttribute("audit", auditLog.search(auditQuery));
        model.addAttribute("labels", LABELS);
        model.addAttribute("auditTones", AUDIT_TONES);
        return "dashboard :: auditPanel";
    }

    @PostMapping("/admin/servers")
    String registerServer(Principal user, RedirectAttributes redirect, @RequestParam String code,
                          @RequestParam String name, @RequestParam(defaultValue = "") String domain,
                          @RequestParam int vcpus, @RequestParam int disk, @RequestParam(required = false) Integer memory,
                          @RequestParam(required = false) BigDecimal memoryGib) {
        return change(redirect, "/admin#servers", "서버와 자원 풀을 등록했습니다.", () ->
                redirect.addFlashAttribute("workerToken",
                        servers.register(user.getName(), code, name, domain,
                                new LabService.Size(vcpus, ResourceUnits.fromForm(memory, memoryGib), disk))));
    }

    @PostMapping("/admin/servers/{code}/accepting")
    String markServer(@PathVariable String code, Principal user, RedirectAttributes redirect,
                      @RequestParam boolean accepting) {
        return change(redirect, "/admin#servers", accepting ? "서버가 신규 배정을 받습니다." : "신규 승인과 배정을 일시중지했습니다.",
                () -> servers.setAccepting(user.getName(), code, accepting));
    }

    @PostMapping("/admin/servers/{code}/token")
    String rotateToken(@PathVariable String code, Principal user, RedirectAttributes redirect) {
        return change(redirect, "/admin#servers", "새 작업 처리기 토큰을 발급했습니다.",
                () -> redirect.addFlashAttribute("workerToken", servers.rotate(user.getName(), code)));
    }

    @PostMapping("/admin/accounts")
    String createAccount(Principal user, RedirectAttributes redirect, @RequestParam String username,
                         @RequestParam String name, @RequestParam String role, @RequestParam String password) {
        return change(redirect, "/admin#directory", "계정을 등록했습니다.",
                () -> directory.createAccount(user.getName(), username, name, role, password));
    }

    @PostMapping("/admin/courses")
    String createCourse(Principal user, RedirectAttributes redirect, @RequestParam String code,
                        @RequestParam String name, @RequestParam long instructor) {
        return change(redirect, "/admin#directory", "수업을 등록했습니다.",
                () -> directory.createCourse(user.getName(), code, name, instructor));
    }

    @PostMapping("/admin/accounts/institution")
    String linkInstitutionAccount(Principal user, RedirectAttributes redirect, @RequestParam String username,
                                  @RequestParam String subject) {
        return change(redirect, "/admin#directory", "기관 계정에 연결했습니다.",
                () -> institutionLogin.link(user.getName(), username, subject));
    }

    @PostMapping("/admin/vm-jobs/{id}/recover")
    String recoverVmJob(@PathVariable long id, Principal user, RedirectAttributes redirect) {
        return change(redirect, "/admin#review", "VM 상태 확인과 재처리를 요청했습니다.",
                () -> jobs.requestRecovery(id, mock, user.getName()));
    }

    @GetMapping("/instructor")
    String instructor(Principal user, Model model, @RequestParam(required = false) Long rosterCourse) {
        var pools = labs.pools();
        var courses = labs.courses(user.getName());
        model.addAttribute("labs", labs.labs(user.getName()));
        model.addAttribute("courses", courses);
        if (!courses.isEmpty()) {
            long selected = courses.stream().map(row -> ((Number) row.get("course_id")).longValue())
                    .filter(id -> id.equals(rosterCourse)).findFirst()
                    .orElse(((Number) courses.getFirst().get("course_id")).longValue());
            model.addAttribute("rosterCourse", selected);
            model.addAttribute("enrolled", directory.enrolled(user.getName(), selected));
        }
        model.addAttribute("pools", pools);
        model.addAttribute("canRequest", pools.stream().anyMatch(pool -> Boolean.TRUE.equals(pool.get("accepting"))));
        model.addAttribute("rosterMaxBytes", CourseDirectory.MAX_ROSTER_BYTES);
        model.addAttribute("templates", servers.templates());
        model.addAttribute("operationalAlerts", alerts.instructor(user.getName()));
        return dashboard(model, "instructor", "내 수업 실습");
    }

    @GetMapping("/instructor/alerts")
    String instructorAlerts(Principal user, Model model, HttpServletResponse response) {
        response.setHeader("Cache-Control", CacheControl.noStore().getHeaderValue());
        model.addAttribute("operationalAlerts", alerts.instructor(user.getName()));
        return "dashboard :: operationalAlerts";
    }

    @PostMapping("/instructor/roster")
    String importRoster(Principal user, RedirectAttributes redirect, @RequestParam long course,
                        @RequestParam MultipartFile csv, @RequestParam(defaultValue = "false") boolean apply) {
        try {
            redirect.addFlashAttribute("rosterImportNotice", directory.importRoster(user.getName(), course, csv, apply));
        } catch (LabService.Rejected error) {
            redirect.addFlashAttribute("rosterImportError", error.getMessage());
        }
        return "redirect:" + rosterUrl(course, "roster-import-result");
    }

    @GetMapping("/instructor/roster/sample.csv")
    ResponseEntity<String> rosterSample() {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .header("Content-Disposition", "attachment; filename=labpool-roster-sample.csv")
                .body("username\r\nstudent1\r\nstudent2\r\n");
    }

    @PostMapping("/instructor/roster/{course}/students")
    String addStudent(@PathVariable long course, @RequestParam String username, Principal user, RedirectAttributes redirect) {
        return change(redirect, rosterUrl(course, "enrollment"), "수강생을 추가했습니다.",
                () -> directory.addStudent(user.getName(), course, username));
    }

    @PostMapping("/instructor/roster/{course}/students/{student}/remove")
    String removeStudent(@PathVariable long course, @PathVariable long student, Principal user, RedirectAttributes redirect) {
        return change(redirect, rosterUrl(course, "enrollment"), "수업 명단에서 수강생을 삭제했습니다.",
                () -> directory.removeStudent(user.getName(), course, student));
    }

    private String rosterUrl(long course, String section) {
        return "/instructor?rosterCourse=" + course + "#" + section;
    }

    @GetMapping("/instructor/labs/{id}")
    String roster(@PathVariable long id, Principal user, Model model) {
        return showRoster(id, user, model, false);
    }

    @GetMapping("/admin/labs/{id}")
    String adminRoster(@PathVariable long id, Principal user, Model model) {
        return showRoster(id, user, model, true);
    }

    @GetMapping("/{role:admin|instructor}/labs/{id}/progress")
    String rosterProgress(@PathVariable String role, @PathVariable long id, Principal user, Model model,
                          HttpServletResponse response) {
        boolean admin = role.equals("admin");
        try {
            var lab = labs.labDetails(admin ? "" : user.getName(), id);
            addRosterProgress(model, lab, labs.roster(user.getName(), id, admin), admin);
        } catch (LabService.Rejected error) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        response.setHeader("Cache-Control", CacheControl.noStore().getHeaderValue());
        model.addAttribute("labels", LABELS);
        return "dashboard :: rosterProgress";
    }

    private String showRoster(long id, Principal user, Model model, boolean admin) {
        try {
            var lab = labs.labDetails(admin ? "" : user.getName(), id);
            boolean pending = "REQUESTED".equals(lab.get("status"));
            boolean showAssignments = !pending && !"REJECTED".equals(lab.get("status"));
            model.addAttribute("adminRoster", admin);
            model.addAttribute("lab", lab);
            model.addAttribute("showAssignments", showAssignments);
            if (showAssignments) {
                var recipients = labs.roster(user.getName(), id, admin);
                model.addAttribute("hasEnrolledStudents", recipients.stream()
                        .anyMatch(row -> Boolean.FALSE.equals(row.get("is_instructor"))));
                model.addAttribute("unassigned", recipients.stream().filter(row -> row.get("assignment_id") == null).toList());
                addRosterProgress(model, lab, recipients, admin);
            }
            if (admin && pending) model.addAttribute("approval", labs.approvalReview(user.getName(), id));
            return dashboard(model, "roster", admin && pending ? "실습 승인 검토" : "실습 상세");
        } catch (LabService.Rejected error) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private void addRosterProgress(Model model, Map<String, Object> lab, List<Map<String, Object>> recipients,
                                   boolean admin) {
        var active = recipients.stream().filter(row -> row.get("assignment_id") != null).toList();
        boolean online = mock || "ONLINE".equals(lab.get("server_health"));
        var counts = new EnumMap<BatchStage, Long>(BatchStage.class);
        for (var row : active) {
            BatchStage stage = batchStage(row, online);
            row.put("batch_stage", stage);
            counts.merge(stage, 1L, Long::sum);
        }
        model.addAttribute("lab", lab);
        model.addAttribute("adminRoster", admin);
        model.addAttribute("activeAssignments", active);
        model.addAttribute("readyCount", counts.getOrDefault(BatchStage.READY, 0L));
        model.addAttribute("batchCounts", Arrays.stream(BatchStage.values())
                .filter(counts::containsKey).map(stage -> new BatchCount(stage, counts.get(stage))).toList());
    }

    private BatchStage batchStage(Map<String, Object> row, boolean online) {
        if (Boolean.TRUE.equals(row.get("needs_review"))) return BatchStage.REVIEW;
        return switch ((String) row.get("status")) {
            case "READY" -> BatchStage.READY;
            case "OFFERED" -> BatchStage.OFFERED;
            case "RELEASING" -> BatchStage.RELEASING;
            default -> "RUNNING".equals(row.get("creation_status")) ? BatchStage.CREATING
                    : online ? BatchStage.QUEUED : BatchStage.CONNECTION;
        };
    }

    @GetMapping("/student")
    String student(Principal user, Model model) {
        ownAssignments(user, model, "student");
        return dashboard(model, "student", "내 실습 VM");
    }

    @GetMapping("/instructor/assignments")
    String instructorAssignments(Principal user, Model model) {
        ownAssignments(user, model, "instructor");
        return dashboard(model, "instructor-assignments", "내 실습 VM");
    }

    @GetMapping("/{role:student|instructor}/assignments/status")
    String assignmentStatus(@PathVariable String role, Principal user, Model model, HttpServletResponse response) {
        response.setHeader("Cache-Control", CacheControl.noStore().getHeaderValue());
        ownAssignments(user, model, role);
        model.addAttribute("labels", LABELS);
        model.addAttribute("mock", mock);
        return "dashboard :: studentAssignments";
    }

    private void ownAssignments(Principal user, Model model, String role) {
        var groups = labs.studentAssignments(user.getName(), mock).stream().collect(Collectors.partitioningBy(
                row -> "RELEASED".equals(row.get("status")) || "DECLINED".equals(row.get("status"))));
        model.addAttribute("assignmentPath", "/" + role + "/assignments");
        model.addAttribute("instructorAssignments", role.equals("instructor"));
        model.addAttribute("assignments", groups.get(false));
        model.addAttribute("pastAssignments", groups.get(true));
    }

    @PostMapping("/instructor/labs")
    String request(Principal user, RedirectAttributes redirect, @RequestParam long course, @RequestParam long pool,
                   @RequestParam String title, @RequestParam LocalDateTime start, @RequestParam LocalDateTime end,
                   @RequestParam int vcpus, @RequestParam int disk, @RequestParam(required = false) Integer memory,
                   @RequestParam(required = false) BigDecimal memoryGib,
                   @RequestParam(required = false) Integer templateVmid, @RequestParam(required = false) Integer participants) {
        try {
            labs.request(user.getName(), course, pool, title, start.atZone(KOREA).toOffsetDateTime(),
                    end.atZone(KOREA).toOffsetDateTime(),
                    new LabService.Size(vcpus, ResourceUnits.fromForm(memory, memoryGib), disk), templateVmid, participants);
            redirect.addFlashAttribute("notice", "실습 승인 요청을 저장했습니다.");
            return "redirect:/instructor";
        } catch (LabService.Rejected error) {
            redirect.addFlashAttribute("error", error.getMessage());
            var draftMemory = memoryGib != null || memory == null ? memoryGib : ResourceUnits.toGib(memory);
            redirect.addFlashAttribute("labDraft", new LabDraft(course, pool, title, start, end, vcpus, draftMemory, disk, templateVmid, participants));
            return "redirect:/instructor#request";
        }
    }

    @PostMapping("/admin/labs/{id}/decision")
    String decision(@PathVariable long id, Principal user, RedirectAttributes redirect, @RequestParam boolean approve,
                    @RequestParam(required = false) String reason) {
        return change(redirect, "/admin/labs/" + id, approve ? "실습을 승인했습니다." : "요청을 반려했습니다.",
                () -> labs.decide(user.getName(), id, approve, reason));
    }

    @PostMapping("/admin/labs/{id}/cancel")
    String cancelLab(@PathVariable long id, Principal user, RedirectAttributes redirect) {
        return change(redirect, "/admin/labs/" + id, "실습 취소를 요청했습니다.",
                () -> labs.cancelLab(user.getName(), id));
    }

    @PostMapping("/admin/labs/{lab}/assignments/{id}/release")
    String adminReclaim(@PathVariable long lab, @PathVariable long id, Principal user, RedirectAttributes redirect) {
        return change(redirect, "/admin/labs/" + lab, "배정 취소 또는 VM 회수를 요청했습니다.",
                () -> labs.cancelAssignment(user.getName(), lab, id));
    }

    @PostMapping("/instructor/labs/{id}/assign")
    String assign(@PathVariable long id, Principal user, RedirectAttributes redirect,
                  @RequestParam(name = "students", required = false) List<Long> recipients, @RequestParam int vcpus,
                  @RequestParam int disk, @RequestParam(required = false) Integer memory,
                  @RequestParam(required = false) BigDecimal memoryGib, @RequestParam(defaultValue = "false") boolean provision) {
        return change(redirect, "/instructor/labs/" + id,
                provision ? "선택한 계정의 VM 생성을 요청했습니다." : "선택한 계정에 배정했습니다.",
                () -> labs.assign(user.getName(), id, recipients,
                        new LabService.Size(vcpus, ResourceUnits.fromForm(memory, memoryGib), disk), provision));
    }

    @PostMapping("/instructor/labs/{lab}/assignments/{id}/release")
    String reclaim(@PathVariable long lab, @PathVariable long id, Principal user, RedirectAttributes redirect) {
        return change(redirect, "/instructor/labs/" + lab, "회수를 요청했습니다.", () -> labs.release(user.getName(), id, true, lab));
    }

    @PostMapping("/{role:student|instructor}/assignments/{id}/decision")
    String respond(@PathVariable String role, @PathVariable long id, Principal user, RedirectAttributes redirect, @RequestParam boolean accept) {
        return change(redirect, assignmentHome(role), accept ? "VM 준비를 요청했습니다." : "배정을 거절했습니다.",
                () -> labs.respond(user.getName(), id, accept));
    }

    @PostMapping("/{role:student|instructor}/assignments/{id}/release")
    String release(@PathVariable String role, @PathVariable long id, Principal user, RedirectAttributes redirect) {
        return change(redirect, assignmentHome(role), "VM 반납을 요청했습니다.", () -> labs.release(user.getName(), id, false));
    }

    @PostMapping("/{role:student|instructor}/assignments/{id}/power")
    String power(@PathVariable String role, @PathVariable long id, Principal user, RedirectAttributes redirect, @RequestParam String operation,
                 @RequestParam(defaultValue = "false") boolean resetConfirmed) {
        return change(redirect, assignmentHome(role), "VM 제어를 요청했습니다. 이 화면에서 처리 상태를 확인할 수 있습니다.",
                () -> labs.power(user.getName(), id, operation, resetConfirmed, mock));
    }

    @GetMapping("/{role:student|instructor}/assignments/{id}/key")
    ResponseEntity<byte[]> download(@PathVariable long id, Principal user) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header("Content-Disposition", "attachment; filename=labpool-" + id + ".pem")
                    .body(keys.download(id, user.getName()));
        } catch (LabService.Rejected error) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private static String assignmentHome(String role) {
        return role.equals("instructor") ? "/instructor/assignments" : "/student";
    }

    private String dashboard(Model model, String view, String title) {
        model.addAttribute("view", view);
        model.addAttribute("pageTitle", title);
        model.addAttribute("labels", LABELS);
        model.addAttribute("mock", mock);
        return "dashboard";
    }

    private static String change(RedirectAttributes redirect, String location, String message, Runnable action) {
        try {
            action.run();
            redirect.addFlashAttribute("notice", message);
        } catch (LabService.Rejected error) {
            redirect.addFlashAttribute("error", error.getMessage());
        }
        return "redirect:" + location;
    }
}
