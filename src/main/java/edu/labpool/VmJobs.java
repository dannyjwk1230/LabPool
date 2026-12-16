package edu.labpool;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class VmJobs {
    record Job(long id, long assignment, String operation, int vcpus, int memory, int disk,
               String publicKey, Integer vmId, int attempt, boolean recovering, Integer templateVmid,
               String vmidDomain, long resetRevision, boolean linkedCreate) {}

    private record ClaimState(String status, int attempt) {}

    enum ReviewStatus {
        ALL("전체", "neutral"),
        WAITING_CONNECTION("서버 연결 대기", "orange"),
        QUEUED("작업 대기", "neutral"),
        RUNNING("진행 중", "indigo"),
        NEEDS_REVIEW("확인 필요", "red"),
        DONE("완료", "green"),
        CANCELLED("취소", "neutral");

        private final String label;
        private final String tone;

        ReviewStatus(String label, String tone) {
            this.label = label;
            this.tone = tone;
        }

        public String label() { return label; }
        public String tone() { return tone; }

        static ReviewStatus fromFilter(String filter) {
            return Arrays.stream(values()).filter(status -> status.name().equals(filter)).findFirst().orElse(ALL);
        }
    }

    record ReviewFilter(ReviewStatus status, long count) {}
    record ReviewRow(long id, long assignment, long labId, String title, String server, String operation, Integer vmId,
                     ReviewStatus status, String detail, String requestedKst, String startedKst, String finishedKst,
                     boolean canRecover) {}
    record ReviewPage(ReviewStatus selected, List<ReviewFilter> filters, List<ReviewRow> rows,
                      long page, long pages, long total, long needsReview) {}

    private static final int JOBS_PER_PAGE = 20;
    private static final int LINKED_CREATE_LIMIT = 4;
    private static final String REVIEW_SOURCE = """
            WITH jobs_with_health AS (
                SELECT j.job_id, j.assignment_id, l.lab_id, l.title, s.display_name AS server_name,
                       j.operation, j.status, j.review_reason, j.recovering, j.created_at, j.claimed_at, j.finished_at,
                       v.external_vm_id, v.released_at, s.free_vmids, (%s) AS server_health
                FROM vm_jobs j JOIN assignments a USING (assignment_id) JOIN labs l USING (lab_id)
                JOIN resource_pools p USING (pool_id) JOIN proxmox_servers s USING (server_id)
                LEFT JOIN vm_instances v ON v.assignment_id = j.assignment_id
            ), review_jobs AS (
                SELECT *, CASE WHEN status = 'QUEUED' AND NOT :mock AND server_health IN ('WAITING','OFFLINE')
                               THEN 'WAITING_CONNECTION' ELSE status END AS review_status
                FROM jobs_with_health
            )
            """.formatted(ServerRegistry.HEALTH_STATUS);

    record Result(Integer vmId, String host, Integer port, String user,
                  String jumpHost, Integer jumpPort, String jumpUser, Boolean jumpExec, Integer templateVmid) {
        Result(Integer vmId, String host, Integer port, String user) {
            this(vmId, host, port, user, null, null, null, null, null);
        }
    }

    private final JdbcClient jdbc;
    private final LabService labs;
    private final ServerRegistry servers;

    VmJobs(JdbcClient jdbc, LabService labs, ServerRegistry servers) {
        this.jdbc = jdbc;
        this.labs = labs;
        this.servers = servers;
    }

    @Transactional
    Optional<Job> claim() {
        return claimQueued(null, true, true, 0, List.of());
    }

    @Transactional
    Optional<Job> claim(ServerRegistry.Server server, List<Integer> availableVmIds) {
        return claim(server, availableVmIds, false);
    }

    @Transactional
    Optional<Job> claim(ServerRegistry.Server server, List<Integer> availableVmIds, boolean powerSupported) {
        return claim(server, availableVmIds, powerSupported, 0, List.of());
    }

    @Transactional
    Optional<Job> claim(ServerRegistry.Server server, List<Integer> availableVmIds, boolean powerSupported,
                        int defaultTemplate, List<Integer> linkedTemplates) {
        // Serialize the slot check and VMID reservation across competing workers in the same domain.
        jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtext(current_schema() || '.labpool-vmid.' || ?)::bigint)")
                .param(server.domain()).query(Integer.class).single();
        Integer freeVmId = null;
        if (!availableVmIds.isEmpty()) {
            var reserved = new HashSet<>(jdbc.sql("""
                    SELECT external_vm_id FROM vm_instances WHERE released_at IS NULL AND vmid_domain = :domain
                      AND external_vm_id IN (:candidates)
                    """).param("domain", server.domain()).param("candidates", availableVmIds).query(Integer.class).list());
            freeVmId = availableVmIds.stream().filter(id -> !reserved.contains(id)).findFirst().orElse(null);
        }
        var claimed = claimQueued(server.id(), freeVmId != null, powerSupported, defaultTemplate, linkedTemplates);
        if (claimed.isEmpty() || !claimed.get().operation().equals("CREATE") || claimed.get().vmId() != null) return claimed;
        var job = claimed.get();
        jdbc.sql("INSERT INTO vm_instances (assignment_id, external_vm_id, vmid_domain) VALUES (?, ?, ?)")
                .params(job.assignment(), freeVmId, server.domain()).update();
        return Optional.of(readJob(job.id(), server.id()));
    }

    private Optional<Job> claimQueued(Long serverId, boolean allowCreate, boolean powerSupported,
                                      int defaultTemplate, List<Integer> linkedTemplates) {
        return jdbc.sql("""
                WITH running AS (
                    SELECT count(*) AS total, bool_and(j.linked_create) AS all_linked
                    FROM vm_jobs j JOIN assignments a USING (assignment_id) JOIN labs l USING (lab_id)
                    JOIN resource_pools p USING (pool_id)
                    WHERE p.server_id = :server AND j.status = 'RUNNING'
                ), next AS (
                    SELECT j.job_id, j.operation = 'CREATE' AND
                        COALESCE(v.source_template_vmid, l.template_vmid, :defaultTemplate) IN (:linkedTemplates) AS linked_create
                    FROM vm_jobs j JOIN assignments a USING (assignment_id)
                    JOIN labs l USING (lab_id) JOIN resource_pools p USING (pool_id)
                    LEFT JOIN vm_instances v ON v.assignment_id = j.assignment_id
                    WHERE j.status = 'QUEUED' AND (CAST(:server AS bigint) IS NULL OR p.server_id = :server)
                    AND (j.operation <> 'CREATE' OR (
                        :allowCreate AND a.status = 'PROVISIONING' AND l.status = 'APPROVED'
                        AND l.starts_at <= statement_timestamp() AND l.ends_at > statement_timestamp()
                    ) OR (j.recovering AND EXISTS (
                        SELECT 1 FROM vm_instances v WHERE v.assignment_id = j.assignment_id AND v.released_at IS NULL
                    )))
                    AND (j.operation = 'CREATE' OR (j.operation = 'RELEASE' AND NOT EXISTS (
                        SELECT 1 FROM vm_jobs b WHERE b.assignment_id = j.assignment_id
                        AND b.operation IN ('START','REBOOT','RESET') AND b.status IN ('QUEUED','RUNNING','NEEDS_REVIEW')
                    )) OR (j.operation IN ('START','REBOOT','RESET') AND :powerSupported))
                    AND (:powerSupported OR j.operation <> 'RELEASE' OR NOT EXISTS (
                        SELECT 1 FROM vm_instances v WHERE v.assignment_id = j.assignment_id AND v.reset_revision > 0
                    ))
                    ORDER BY j.job_id LIMIT 1 FOR UPDATE OF j SKIP LOCKED
                ), claimed AS (
                    UPDATE vm_jobs j SET status = 'RUNNING', claimed_at = now(), attempt = j.attempt + 1,
                        linked_create = next.linked_create
                    FROM next CROSS JOIN running WHERE j.job_id = next.job_id
                      AND (running.total = 0 OR (running.total < :linkedLimit AND running.all_linked AND next.linked_create))
                    RETURNING j.*
                )
                SELECT j.job_id, j.assignment_id, j.operation, a.vcpus, a.memory_mib,
                    a.disk_gib, j.ssh_public_key, v.external_vm_id, j.attempt, j.recovering,
                    COALESCE(v.source_template_vmid, l.template_vmid),
                    s.vmid_domain, COALESCE(v.reset_revision, 0), j.linked_create
                FROM claimed j JOIN assignments a USING (assignment_id)
                JOIN labs l USING (lab_id) JOIN resource_pools p USING (pool_id) JOIN proxmox_servers s USING (server_id)
                LEFT JOIN vm_instances v USING (assignment_id)
                """).param("allowCreate", allowCreate).param("powerSupported", powerSupported)
                .param("server", serverId, java.sql.Types.BIGINT).param("linkedLimit", LINKED_CREATE_LIMIT)
                .param("defaultTemplate", defaultTemplate)
                .param("linkedTemplates", linkedTemplates.isEmpty() ? List.of(-1) : linkedTemplates)
                .query(VmJobs::mapJob).optional();
    }

    @Transactional
    void complete(long id, int attempt, Result result, boolean real) {
        complete(id, attempt, result, real, null);
    }

    @Transactional
    void complete(long id, int attempt, Result result, boolean real, Long serverId) {
        Job job = readJob(id, serverId);
        LabService.Lab lab = labs.findLab(labs.findAssignment(job.assignment(), false).lab(), true);
        LabService.Assignment assignment = labs.findAssignment(job.assignment(), true);
        var claim = jdbc.sql("SELECT status, attempt FROM vm_jobs WHERE job_id = ? FOR UPDATE")
                .param(id).query((row, index) -> new ClaimState(row.getString(1), row.getInt(2))).single();
        if (attempt < 1 || claim.attempt() != attempt) {
            throw new LabService.Rejected("이전 실행에서 전송한 VM 작업 결과입니다.");
        }
        if (claim.status().equals("DONE")) return;
        if (!claim.status().equals("RUNNING")) throw new LabService.Rejected("실행 중인 VM 작업이 아닙니다.");

        if (job.operation().equals("CREATE")) {
            boolean cancelRequested = assignment.status().equals("RELEASING");
            if ((!assignment.status().equals("PROVISIONING") && !cancelRequested)
                    || result.vmId() == null || result.vmId() <= 0) {
                throw new LabService.Rejected("VM 생성 결과가 배정 상태와 일치하지 않습니다.");
            }
            if (real && (!result.vmId().equals(job.vmId()) || !validResult(result) || !validTemplate(job, result))) {
                throw new LabService.Rejected("예약된 VMID, 선택한 템플릿과 유효한 SSH 접속 정보가 필요합니다.");
            }
            jdbc.sql("""
                    INSERT INTO vm_instances (assignment_id, external_vm_id, ssh_host, ssh_port, ssh_user,
                                              ssh_jump_host, ssh_jump_port, ssh_jump_user, ssh_jump_exec, vmid_domain)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (assignment_id) DO UPDATE SET ssh_host = EXCLUDED.ssh_host, ssh_port = EXCLUDED.ssh_port,
                          ssh_user = EXCLUDED.ssh_user, ssh_jump_host = EXCLUDED.ssh_jump_host,
                          ssh_jump_port = EXCLUDED.ssh_jump_port, ssh_jump_user = EXCLUDED.ssh_jump_user,
                          ssh_jump_exec = EXCLUDED.ssh_jump_exec
                    """).param(1, job.assignment()).param(2, result.vmId())
                    .param(3, result.host(), java.sql.Types.VARCHAR).param(4, result.port(), java.sql.Types.INTEGER)
                    .param(5, result.user(), java.sql.Types.VARCHAR)
                    .param(6, result.jumpHost(), java.sql.Types.VARCHAR).param(7, result.jumpPort(), java.sql.Types.INTEGER)
                    .param(8, result.jumpUser(), java.sql.Types.VARCHAR).param(9, Boolean.TRUE.equals(result.jumpExec()))
                    .param(10, job.vmidDomain()).update();
            markRunning(job);
            rememberTemplate(job, result);
            if (!cancelRequested && lab.status().equals("APPROVED") && lab.end().isAfter(labs.now())) {
                labs.setAssignment(job.assignment(), "READY");
            } else {
                labs.queueRelease(job.assignment());
            }
        } else if (job.operation().equals("RELEASE")) {
            if (!assignment.status().equals("RELEASING") || job.vmId() == null || !job.vmId().equals(result.vmId())) {
                throw new LabService.Rejected("회수 결과가 배정된 VM과 일치하지 않습니다.");
            }
            jdbc.sql("DELETE FROM assignment_keys WHERE assignment_id = ?").param(job.assignment()).update();
            jdbc.sql("UPDATE vm_instances SET released_at = now() WHERE assignment_id = ?")
                    .param(job.assignment()).update();
            labs.setAssignment(job.assignment(), "RELEASED");
            labs.closeIfEmpty(lab.id());
        } else {
            if ((!assignment.status().equals("READY") && !assignment.status().equals("RELEASING"))
                    || job.vmId() == null || !job.vmId().equals(result.vmId())) {
                throw new LabService.Rejected("전원 제어 결과가 배정된 VM과 일치하지 않습니다.");
            }
            if (job.operation().equals("RESET")) {
                if (real && (!validResult(result) || !validTemplate(job, result))) {
                    throw new LabService.Rejected("초기화된 VM의 SSH 접속 정보가 필요합니다.");
                }
                jdbc.sql("""
                        UPDATE vm_instances SET reset_revision = ?, ssh_host = ?, ssh_port = ?, ssh_user = ?,
                            ssh_jump_host = ?, ssh_jump_port = ?, ssh_jump_user = ?, ssh_jump_exec = ? WHERE assignment_id = ?
                        """).param(1, id).param(2, result.host(), java.sql.Types.VARCHAR)
                        .param(3, result.port(), java.sql.Types.INTEGER).param(4, result.user(), java.sql.Types.VARCHAR)
                        .param(5, result.jumpHost(), java.sql.Types.VARCHAR).param(6, result.jumpPort(), java.sql.Types.INTEGER)
                        .param(7, result.jumpUser(), java.sql.Types.VARCHAR).param(8, Boolean.TRUE.equals(result.jumpExec()))
                        .param(9, job.assignment()).update();
                rememberTemplate(job, result);
            }
            markRunning(job);
        }
        jdbc.sql("""
                UPDATE vm_jobs SET status = 'DONE', finished_at = now(),
                    ssh_public_key = CASE WHEN operation = 'CREATE' THEN ssh_public_key END WHERE job_id = ?
                """).param(id).update();
        servers.audit(serverId == null ? "preview" : "worker:" + serverId, "VM_" + job.operation(), "작업 " + id);
    }

    private void markRunning(Job job) {
        jdbc.sql("UPDATE vm_instances SET power_state = 'RUNNING', power_checked_at = clock_timestamp() WHERE assignment_id = ?")
                .param(job.assignment()).update();
    }

    private void rememberTemplate(Job job, Result result) {
        if (result.templateVmid() != null) {
            jdbc.sql("UPDATE vm_instances SET source_template_vmid = ? WHERE assignment_id = ?")
                    .params(result.templateVmid(), job.assignment()).update();
        }
    }

    @Transactional
    boolean flag(long id, int attempt, String reason) {
        return flag(id, attempt, reason, null);
    }

    @Transactional
    boolean flag(long id, int attempt, String reason, Long serverId) {
        int flagged = jdbc.sql("""
                UPDATE vm_jobs SET status = 'NEEDS_REVIEW', review_reason = left(:reason, 300)
                WHERE job_id = :id AND attempt = :attempt AND status = 'RUNNING'
                AND (CAST(:server AS bigint) IS NULL OR EXISTS (
                    SELECT 1 FROM assignments a JOIN labs l USING (lab_id) JOIN resource_pools p USING (pool_id)
                    WHERE a.assignment_id = vm_jobs.assignment_id AND p.server_id = :server
                ))
                """).param("reason", reason).param("id", id).param("attempt", attempt)
                .param("server", serverId, java.sql.Types.BIGINT).update();
        if (flagged == 1) servers.audit(serverId == null ? "preview" : "worker:" + serverId, "VM_REVIEW", "작업 " + id);
        return flagged == 1;
    }

    @Transactional
    void requestRecovery(long id, boolean mock) {
        requestRecovery(id, mock, "admin");
    }

    @Transactional
    void requestRecovery(long id, boolean mock, String actor) {
        int queued = jdbc.sql("""
                UPDATE vm_jobs j SET status = 'QUEUED', recovering = true, claimed_at = NULL
                WHERE j.job_id = :id AND j.status = 'NEEDS_REVIEW' AND (:mock OR EXISTS (
                    SELECT 1 FROM vm_instances v WHERE v.assignment_id = j.assignment_id AND v.released_at IS NULL
                ))
                """).param("id", id).param("mock", mock).update();
        if (queued != 1) throw new LabService.Rejected("재처리할 수 있는 VM 작업이 아닙니다.");
        servers.audit(actor, "VM_RECOVER", "작업 " + id);
    }

    void reviewExpired() {
        jdbc.sql("""
                UPDATE vm_jobs SET status = 'NEEDS_REVIEW', review_reason = '처리기의 결과 응답 시간이 초과됐습니다.'
                    WHERE status = 'RUNNING'
                    AND claimed_at < now() - CASE WHEN operation = 'RESET' THEN interval '45 minutes' ELSE interval '30 minutes' END
                """).update();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    ReviewPage reviewJobs(String filter, long requestedPage, boolean mock) {
        var counts = new EnumMap<ReviewStatus, Long>(ReviewStatus.class);
        jdbc.sql(REVIEW_SOURCE + "SELECT review_status, count(*) FROM review_jobs GROUP BY review_status")
                .param("mock", mock)
                .query((rs, row) -> Map.entry(ReviewStatus.valueOf(rs.getString(1)), rs.getLong(2)))
                .list().forEach(entry -> counts.put(entry.getKey(), entry.getValue()));
        counts.put(ReviewStatus.ALL, counts.values().stream().mapToLong(Long::longValue).sum());
        var filters = Arrays.stream(ReviewStatus.values())
                .map(status -> new ReviewFilter(status, counts.getOrDefault(status, 0L))).toList();
        ReviewStatus selected = ReviewStatus.fromFilter(filter);
        long total = counts.getOrDefault(selected, 0L);
        long pages = Math.max(1, Math.ceilDiv(total, JOBS_PER_PAGE));
        long page = Math.clamp(requestedPage, 1, pages);
        var rows = jdbc.sql(REVIEW_SOURCE + """
                SELECT job_id, assignment_id, lab_id, title, server_name, operation, external_vm_id, review_status,
                    CASE
                        WHEN review_status = 'NEEDS_REVIEW' THEN review_reason
                        WHEN review_status = 'WAITING_CONNECTION' THEN '서버가 연결되면 처리합니다.'
                        WHEN review_status = 'QUEUED' AND NOT :mock AND server_health = 'DEGRADED'
                            THEN '서버 점검 상태를 확인하세요.'
                        WHEN review_status = 'QUEUED' AND NOT :mock AND operation = 'CREATE' AND free_vmids = 0
                            AND (NOT recovering OR external_vm_id IS NULL OR released_at IS NOT NULL)
                            THEN '빈 VMID가 나면 VM 생성을 시작합니다.'
                        WHEN review_status = 'QUEUED' AND recovering THEN '재처리 요청이 등록되었습니다.'
                    END AS detail,
                    to_char(created_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI:SS') AS requested_kst,
                    to_char(claimed_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI:SS') AS started_kst,
                    to_char(finished_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI:SS') AS finished_kst,
                    review_status = 'NEEDS_REVIEW' AND (:mock OR (external_vm_id IS NOT NULL AND released_at IS NULL))
                        AS can_recover
                FROM review_jobs
                WHERE :filter = 'ALL' OR review_status = :filter
                ORDER BY greatest(created_at, claimed_at, finished_at) DESC, job_id DESC
                LIMIT :limit OFFSET :offset
                """).param("mock", mock).param("filter", selected.name())
                .param("limit", JOBS_PER_PAGE).param("offset", (page - 1) * JOBS_PER_PAGE)
                .query((rs, row) -> new ReviewRow(rs.getLong("job_id"), rs.getLong("assignment_id"), rs.getLong("lab_id"),
                        rs.getString("title"), rs.getString("server_name"), rs.getString("operation"),
                        rs.getObject("external_vm_id", Integer.class), ReviewStatus.valueOf(rs.getString("review_status")),
                        rs.getString("detail"), rs.getString("requested_kst"), rs.getString("started_kst"),
                        rs.getString("finished_kst"), rs.getBoolean("can_recover"))).list();
        return new ReviewPage(selected, filters, rows, page, pages, total, counts.getOrDefault(ReviewStatus.NEEDS_REVIEW, 0L));
    }

    Map<String, Object> summary() {
        return jdbc.sql("""
                SELECT count(*) FILTER (WHERE status = 'READY') AS ready,
                       count(*) FILTER (WHERE status = 'PROVISIONING') AS provisioning,
                       count(*) FILTER (WHERE status = 'RELEASING') AS releasing
                FROM assignments
                """).query().singleRow();
    }

    private Job readJob(long id, Long serverId) {
        return jdbc.sql("""
                SELECT j.job_id, j.assignment_id, j.operation, a.vcpus, a.memory_mib,
                    a.disk_gib, j.ssh_public_key, v.external_vm_id, j.attempt, j.recovering,
                    COALESCE(v.source_template_vmid, l.template_vmid),
                    s.vmid_domain, COALESCE(v.reset_revision, 0), j.linked_create
                FROM vm_jobs j JOIN assignments a USING (assignment_id)
                JOIN labs l USING (lab_id) JOIN resource_pools p USING (pool_id) JOIN proxmox_servers s USING (server_id)
                LEFT JOIN vm_instances v USING (assignment_id)
                WHERE j.job_id = :id AND (CAST(:server AS bigint) IS NULL OR p.server_id = :server)
                """).param("id", id).param("server", serverId, java.sql.Types.BIGINT).query(VmJobs::mapJob).optional()
                .orElseThrow(() -> new LabService.Rejected("VM 작업을 찾을 수 없습니다."));
    }

    private static Job mapJob(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Job(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getInt(4), rs.getInt(5), rs.getInt(6),
                rs.getString(7), rs.getObject(8, Integer.class), rs.getInt(9), rs.getBoolean(10),
                rs.getObject(11, Integer.class), rs.getString(12), rs.getLong(13), rs.getBoolean(14));
    }

    private static boolean validResult(Result result) {
        boolean direct = result.jumpHost() == null && result.jumpPort() == null && result.jumpUser() == null
                && !Boolean.TRUE.equals(result.jumpExec());
        return validSshAddress(result.host(), result.port(), result.user())
                && (direct || validSshAddress(result.jumpHost(), result.jumpPort(), result.jumpUser()));
    }

    private static boolean validTemplate(Job job, Result result) {
        Integer template = result.templateVmid();
        return template == null || (template >= 100 && template <= 999_999_999
                && (job.templateVmid() == null || template.equals(job.templateVmid())));
    }

    private static boolean validSshAddress(String host, Integer port, String user) {
        return host != null && host.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")
                && port != null && port > 0 && port <= 65535
                && user != null && user.matches("[a-z_][a-z0-9_-]{0,31}");
    }
}

@Component
class LifecycleScheduler {
    private final JdbcClient jdbc;
    private final LabService labs;
    private final VmJobs jobs;
    private final boolean mock;
    private final boolean enabled;

    LifecycleScheduler(JdbcClient jdbc, LabService labs, VmJobs jobs,
                       @Value("${labpool.provider}") String provider,
                       @Value("${LABPOOL_SCHEDULER_ENABLED:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.labs = labs;
        this.jobs = jobs;
        this.mock = provider.equals("mock");
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 2000)
    void tick() {
        if (!enabled) return;
        jdbc.sql("SELECT lab_id FROM labs WHERE status = 'APPROVED' AND ends_at <= now() ORDER BY lab_id LIMIT 20")
                .query(Long.class).list().forEach(labs::startClosing);
        jobs.reviewExpired();
        if (mock) {
            jobs.claim().ifPresent(job -> {
                try {
                    int vmId = job.vmId() == null ? Math.toIntExact(1000 + job.assignment()) : job.vmId();
                    jobs.complete(job.id(), job.attempt(), new VmJobs.Result(vmId, null, null, null), false);
                } catch (RuntimeException failure) {
                    jobs.flag(job.id(), job.attempt(), "모의 VM 작업 중 오류가 발생했습니다.");
                    throw failure;
                }
            });
        }
    }
}
