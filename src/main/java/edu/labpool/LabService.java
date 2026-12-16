package edu.labpool;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class LabService {
    record Size(int vcpus, int memory, int disk) {
        boolean follows(Size step) {
            return vcpus > 0 && memory > 0 && disk > 0
                    && vcpus % step.vcpus == 0 && memory % step.memory == 0 && disk % step.disk == 0;
        }

        boolean fits(Size used, int copies, Size capacity) {
            return used.vcpus + (long) vcpus * copies <= capacity.vcpus
                    && used.memory + (long) memory * copies <= capacity.memory
                    && used.disk + (long) disk * copies <= capacity.disk;
        }
    }

    record Pool(long id, Size capacity, Size step, long serverId, boolean accepting, String health, String lastSeenKst) {}

    record Lab(long id, long course, long pool, String status, OffsetDateTime start,
               OffsetDateTime end, Size size, String instructor) {}

    record Reservation(long id, String title, OffsetDateTime start, OffsetDateTime end, Size size, boolean reclaiming) {
        public String startKst() { return KST.format(start); }
        public String endKst() { return KST.format(end); }
    }

    record CapacityWindow(Size available, List<Reservation> reservations) {}
    record ApprovalReview(Pool pool, CapacityWindow window, String blockedReason) {}

    record Assignment(long id, long lab, String status, String owner) {}

    private record PowerTarget(String state, boolean available) {}

    static class Rejected extends RuntimeException {
        Rejected(String message) { super(message); }
    }

    static class ApprovalBlocked extends Rejected {
        ApprovalBlocked(String message) { super(message); }
    }

    private static final DateTimeFormatter KST = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.of("Asia/Seoul"));
    private static final List<String> LEGACY_CONNECTION_HOLDS = List.of(
            "Proxmox 서버 연결을 확인해 주세요. 연결이 정상으로 돌아오면 승인할 수 있습니다.",
            "실습 시작 시각이 지났습니다. 서버 연결이 정상으로 돌아오면 승인할 수 있습니다.");

    private static final String LAB_RECIPIENTS = """
            WITH recipients AS (
                SELECT u.user_id, u.display_name, u.username, false AS is_instructor
                FROM enrollments e JOIN app_users u ON u.user_id = e.student_id
                WHERE e.course_id = :course AND u.role = 'STUDENT'
                UNION ALL
                SELECT u.user_id, u.display_name, u.username, true AS is_instructor
                FROM courses c JOIN app_users u ON u.user_id = c.instructor_id
                WHERE c.course_id = :course AND u.role = 'INSTRUCTOR'
            )
            """;

    private final JdbcClient jdbc;
    private final SshKeys sshKeys;
    private final ServerRegistry servers;
    private final Clock clock = Clock.systemUTC();

    LabService(JdbcClient jdbc, SshKeys sshKeys, ServerRegistry servers) {
        this.jdbc = jdbc;
        this.sshKeys = sshKeys;
        this.servers = servers;
    }

    List<Map<String, Object>> courses(String instructor) {
        return jdbc.sql("""
                SELECT c.course_id, c.course_name, c.course_code FROM courses c
                JOIN app_users u ON u.user_id = c.instructor_id
                WHERE u.username = ? ORDER BY c.course_code
                """).param(instructor).query().listOfRows();
    }

    List<Map<String, Object>> pools() {
        return jdbc.sql("""
                SELECT p.*, s.display_name AS server_name, s.accepting,
                       used.vcpus AS used_vcpus, used.memory_mib AS used_memory, used.disk_gib AS used_disk,
                       greatest(0, p.vcpu_capacity - used.vcpus) AS free_vcpus,
                       greatest(0, p.memory_capacity_mib - used.memory_mib) AS free_memory,
                       greatest(0, p.disk_capacity_gib - used.disk_gib) AS free_disk
                FROM resource_pools p JOIN proxmox_servers s USING (server_id)
                LEFT JOIN LATERAL (
                    SELECT COALESCE(sum(vcpus),0) AS vcpus, COALESCE(sum(memory_mib),0) AS memory_mib,
                           COALESCE(sum(disk_gib),0) AS disk_gib
                    FROM (
                        SELECT l.vcpus,l.memory_mib,l.disk_gib FROM labs l WHERE l.pool_id = p.pool_id
                          AND l.status = 'APPROVED' AND l.starts_at <= now() AND l.ends_at > now()
                        UNION ALL
                        SELECT a.vcpus,a.memory_mib,a.disk_gib FROM labs l JOIN assignments a USING(lab_id)
                          WHERE l.pool_id = p.pool_id AND a.status IN ('PROVISIONING','READY','RELEASING')
                            AND (l.status = 'CLOSING' OR (l.status = 'APPROVED' AND l.ends_at <= now()))
                    ) reservations
                ) used ON true ORDER BY p.pool_name
                """).query().listOfRows();
    }

    List<Map<String, Object>> labs(String instructor) {
        return labs(instructor, null);
    }

    Map<String, Object> labDetails(String instructor, long id) {
        return labs(instructor, id).stream().findFirst().orElseThrow(() -> new Rejected("실습을 찾을 수 없습니다."));
    }

    private List<Map<String, Object>> labs(String instructor, Long id) {
        return jdbc.sql("""
                SELECT l.*, c.course_name, p.pool_name, s.display_name AS server_name, t.display_name AS template_name,
                    u.display_name AS instructor_name,
                    l.status = 'REQUESTED' AND l.approval_hold_reason IS NOT NULL
                        AND l.approval_hold_reason NOT IN (:legacyConnectionHolds) AS approval_held,
                    %s AS server_health,
                    p.vcpu_step, p.memory_step_mib, p.disk_step_gib,
                    COALESCE(l.vcpus / l.planned_students, p.vcpu_step) AS student_vcpus,
                    COALESCE(l.memory_mib / l.planned_students, least(l.memory_mib,
                        ceil(1024.0 / p.memory_step_mib)::integer * p.memory_step_mib)) AS student_memory,
                    COALESCE(l.disk_gib / l.planned_students, least(l.disk_gib,
                        ceil(10.0 / p.disk_step_gib)::integer * p.disk_step_gib)) AS student_disk,
                    l.starts_at <= now() AND l.ends_at > now() AS in_progress,
                    to_char(l.starts_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI') AS starts_kst,
                    to_char(l.ends_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI') AS ends_kst,
                    l.vcpus - COALESCE(a.vcpus, 0) AS free_vcpus,
                    l.memory_mib - COALESCE(a.memory, 0) AS free_memory,
                    l.disk_gib - COALESCE(a.disk, 0) AS free_disk
                FROM labs l JOIN courses c USING (course_id) JOIN resource_pools p USING (pool_id)
                JOIN proxmox_servers s USING (server_id)
                LEFT JOIN server_templates t ON t.server_id = s.server_id AND t.vmid = l.template_vmid
                JOIN app_users u ON u.user_id = c.instructor_id
                LEFT JOIN LATERAL (
                    SELECT sum(vcpus) AS vcpus, sum(memory_mib) AS memory, sum(disk_gib) AS disk
                    FROM assignments WHERE lab_id = l.lab_id
                    AND status IN ('OFFERED','PROVISIONING','READY','RELEASING')
                ) a ON true
                WHERE (:instructor = '' OR u.username = :instructor)
                  AND (CAST(:id AS bigint) IS NULL OR l.lab_id = :id)
                ORDER BY l.starts_at DESC, l.lab_id DESC
                """.formatted(ServerRegistry.HEALTH_STATUS)).param("instructor", instructor).param("id", id, java.sql.Types.BIGINT)
                .param("legacyConnectionHolds", LEGACY_CONNECTION_HOLDS).query().listOfRows();
    }

    List<Map<String, Object>> roster(String actor, long labId, boolean admin) {
        Lab lab = findLab(labId, false);
        if (admin) {
            requireAdmin(actor);
        } else {
            requireInstructor(lab, actor);
        }
        return jdbc.sql(LAB_RECIPIENTS + """
                SELECT r.user_id, r.display_name, r.username, r.is_instructor, a.assignment_id, a.status,
                       creation.status AS creation_status,
                       EXISTS (SELECT 1 FROM vm_jobs j WHERE j.assignment_id = a.assignment_id
                               AND j.status = 'NEEDS_REVIEW') AS needs_review
                FROM recipients r LEFT JOIN assignments a ON a.lab_id = :lab AND a.student_id = r.user_id
                    AND a.status IN ('OFFERED','PROVISIONING','READY','RELEASING')
                LEFT JOIN vm_jobs creation ON creation.assignment_id = a.assignment_id AND creation.operation = 'CREATE'
                ORDER BY r.is_instructor DESC, r.display_name, r.user_id
                """).param("lab", labId).param("course", lab.course()).query().listOfRows();
    }

    List<Map<String, Object>> studentAssignments(String student) {
        return studentAssignments(student, false);
    }

    List<Map<String, Object>> studentAssignments(String student, boolean mock) {
        var rows = jdbc.sql("""
                SELECT a.*, l.title, l.ends_at, c.course_name, v.ssh_host, v.ssh_port, v.ssh_user,
                    v.ssh_jump_host, v.ssh_jump_port, v.ssh_jump_user, v.ssh_jump_exec,
                    v.reset_revision,
                    CASE WHEN v.power_checked_at > now() - interval '2 minutes' OR :mock
                         THEN v.power_state END AS power_state,
                    action.operation AS power_operation, action.status AS power_job_status,
                    extract(epoch FROM l.ends_at)::bigint AS ends_epoch,
                    EXISTS (SELECT 1 FROM vm_jobs j WHERE j.assignment_id = a.assignment_id
                            AND j.operation = 'CREATE' AND j.ssh_public_key IS NOT NULL) AS can_reset,
                    l.status = 'APPROVED' AND l.starts_at <= now() AND l.ends_at > now() AS in_progress,
                    l.ends_at > now() AND l.ends_at <= now() + interval '15 minutes' AS ends_soon,
                    COALESCE(s.power_supported AND s.last_seen >= now() - interval '2 minutes', false) AS power_available,
                    to_char(l.ends_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI') AS ends_kst,
                    EXISTS (SELECT 1 FROM assignment_keys k WHERE k.assignment_id = a.assignment_id) AS has_key,
                    EXISTS (SELECT 1 FROM vm_jobs j WHERE j.assignment_id = a.assignment_id
                            AND j.status = 'NEEDS_REVIEW') AS needs_review,
                    (%s) <> 'ONLINE' AS worker_unavailable,
                    COALESCE(s.free_vmids = 0 AND s.last_seen >= now() - interval '2 minutes', false)
                        AND NOT EXISTS (SELECT FROM vm_instances v2 WHERE v2.assignment_id = a.assignment_id)
                        AS waiting_vmid
                FROM assignments a JOIN app_users u ON u.user_id = a.student_id
                JOIN labs l USING (lab_id) JOIN courses c USING (course_id)
                JOIN resource_pools p USING (pool_id) JOIN proxmox_servers s USING (server_id)
                LEFT JOIN vm_instances v USING (assignment_id)
                LEFT JOIN LATERAL (
                    SELECT operation, status FROM vm_jobs j WHERE j.assignment_id = a.assignment_id
                    AND j.operation IN ('START','REBOOT','RESET') AND j.status IN ('QUEUED','RUNNING','NEEDS_REVIEW')
                ) action ON true
                WHERE u.username = :student
                ORDER BY a.created_at DESC, a.assignment_id DESC
                """.formatted(ServerRegistry.HEALTH_STATUS)).param("student", student).param("mock", mock).query().listOfRows();
        rows.stream().filter(row -> row.get("ssh_host") != null).forEach(row -> {
            String identity = "labpool-" + row.get("assignment_id") + ".pem";
            String proxy = "";
            if (row.get("ssh_jump_host") != null) {
                String gateway = row.get("ssh_jump_user") + "@" + row.get("ssh_jump_host");
                String relay = Boolean.TRUE.equals(row.get("ssh_jump_exec"))
                        ? " -T " + gateway + " labpool-connect %h %p"
                        : " -W %h:%p " + gateway;
                proxy = " -o \"ProxyCommand=ssh -i " + identity + " -o IdentitiesOnly=yes -p " + row.get("ssh_jump_port")
                        + relay + "\"";
            }
            long revision = ((Number) row.get("reset_revision")).longValue();
            String alias = "labpool-assignment-" + row.get("assignment_id") + (revision == 0 ? "" : "-r" + revision);
            row.put("ssh_command", "ssh -i " + identity + " -o IdentitiesOnly=yes"
                    + " -o HostKeyAlias=" + alias + proxy
                    + " -p " + row.get("ssh_port") + " " + row.get("ssh_user") + "@" + row.get("ssh_host"));
        });
        return rows;
    }

    @Transactional
    long request(String instructor, long course, long poolId, String title, OffsetDateTime start,
                 OffsetDateTime end, Size size) {
        return request(instructor, course, poolId, title, start, end, size, null);
    }

    @Transactional
    long request(String instructor, long course, long poolId, String title, OffsetDateTime start,
                 OffsetDateTime end, Size size, Integer templateVmid) {
        return request(instructor, course, poolId, title, start, end, size, templateVmid, null);
    }

    @Transactional
    long request(String instructor, long course, long poolId, String title, OffsetDateTime start,
                 OffsetDateTime end, Size size, Integer templateVmid, Integer participants) {
        boolean owns = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM courses c JOIN app_users u ON u.user_id = c.instructor_id
                    WHERE c.course_id = :course AND u.username = :username AND u.role = 'INSTRUCTOR')
                """).param("course", course).param("username", instructor).query(Boolean.class).single();
        require(owns, "담당 수업을 선택하세요.");
        require(title != null && !title.isBlank() && title.trim().length() <= 120, "실습명을 120자 이내로 입력하세요.");
        require(start != null && end != null && end.isAfter(start), "유효한 시작·종료 시각을 입력하세요.");
        Pool pool = findPool(poolId, true);
        OffsetDateTime moment = now();
        require(end.isAfter(moment), "유효한 시작·종료 시각을 입력하세요.");
        require(pool.accepting(), "이 서버는 신규 실습을 받지 않습니다. 다른 자원 풀을 선택하세요.");
        if (templateVmid != null) {
            boolean available = jdbc.sql("SELECT EXISTS (SELECT 1 FROM server_templates WHERE server_id=? AND vmid=? AND ready)")
                    .params(pool.serverId(), templateVmid).query(Boolean.class).single();
            require(available, "선택한 자원 풀에서 사용할 수 있는 VM 템플릿을 선택하세요.");
        }
        require(size.follows(pool.step()), "자원 사양을 지정된 기본 단위의 양수 배수로 입력하세요.");
        int copies = participants == null ? 1 : participants;
        require(copies > 0, "실습 인원을 한 명 이상 입력하세요.");
        long cpu = (long) size.vcpus() * copies;
        long memory = (long) size.memory() * copies;
        long disk = (long) size.disk() * copies;
        String aboveLimit = shortages(cpu, memory, disk, pool.capacity());
        require(aboveLimit.isEmpty(), "자원 풀의 전체 용량을 초과합니다. 초과량은 " + aboveLimit + "입니다.");
        var total = new Size((int) cpu, (int) memory, (int) disk);
        CapacityWindow window = capacityWindow(pool, start, end, moment);
        String shortage = capacityShortage(total, window.available());
        require(shortage == null, shortage);
        long id = jdbc.sql("""
                INSERT INTO labs (course_id, pool_id, title, starts_at, ends_at, vcpus, memory_mib, disk_gib, template_vmid, planned_students)
                VALUES (:course, :pool, :title, :start, :end, :vcpu, :memory, :disk, :template, :participants) RETURNING lab_id
                """).param("course", course).param("pool", poolId).param("title", title.trim())
                .param("start", start).param("end", end).param("vcpu", total.vcpus())
                .param("memory", total.memory()).param("disk", total.disk())
                .param("participants", participants, java.sql.Types.INTEGER)
                .param("template", templateVmid, java.sql.Types.INTEGER).query(Long.class).single();
        servers.audit(instructor, "LAB_REQUEST", "실습 " + id);
        return id;
    }

    @Transactional(readOnly = true)
    ApprovalReview approvalReview(String admin, long labId) {
        requireAdmin(admin);
        Lab lab = findLab(labId, false);
        if (!lab.status().equals("REQUESTED")) return null;
        Pool pool = findPool(lab.pool(), false);
        OffsetDateTime moment = now();
        CapacityWindow window = lab.end().isAfter(moment) ? capacityWindow(pool, lab.start(), lab.end(), moment) : null;
        return new ApprovalReview(pool, window, approvalBlock(lab, pool, window));
    }

    @Transactional(noRollbackFor = ApprovalBlocked.class)
    void decide(String admin, long labId, boolean approve) {
        decide(admin, labId, approve, null);
    }

    @Transactional(noRollbackFor = ApprovalBlocked.class)
    void decide(String admin, long labId, boolean approve, String reason) {
        long userId = requireAdmin(admin);
        Pool pool = findPool(findLab(labId, false).pool(), true);
        Lab lab = findLab(labId, true);
        require(lab.status().equals("REQUESTED"), "이미 처리된 실습 요청입니다.");
        String decisionReason = null;
        if (approve) {
            OffsetDateTime moment = now();
            CapacityWindow window = lab.end().isAfter(moment) ? capacityWindow(pool, lab.start(), lab.end(), moment) : null;
            String blocked = approvalBlock(lab, pool, window);
            if (blocked != null) {
                jdbc.sql("UPDATE labs SET approval_hold_reason = ? WHERE lab_id = ?").params(blocked, labId).update();
                servers.audit(admin, "LAB_APPROVAL_HELD", "실습 " + labId, blocked);
                // Commit the hold and its audit event. Other failures still roll back.
                throw new ApprovalBlocked(blocked);
            }
        } else {
            decisionReason = reason == null ? "" : reason.strip();
            require(!decisionReason.isBlank() && decisionReason.length() <= 300, "반려 사유를 300자 이내로 입력하세요.");
        }
        jdbc.sql("""
                UPDATE labs SET status = ?, decided_by = ?, decided_at = now(), decision_reason = ?, approval_hold_reason = NULL
                WHERE lab_id = ?
                """).param(1, approve ? "APPROVED" : "REJECTED").param(2, userId)
                .param(3, decisionReason, java.sql.Types.VARCHAR).param(4, labId).update();
        servers.audit(admin, approve ? "LAB_APPROVE" : "LAB_REJECT", "실습 " + labId, decisionReason);
    }

    private String approvalBlock(Lab lab, Pool pool, CapacityWindow window) {
        if (window == null) return "종료 시각이 지난 실습은 승인할 수 없습니다.";
        if (!pool.accepting()) return "이 서버는 신규 승인이 일시중지되어 있습니다.";
        return capacityShortage(lab.size(), window.available());
    }

    private CapacityWindow capacityWindow(Pool pool, OffsetDateTime start, OffsetDateTime end, OffsetDateTime moment) {
        OffsetDateTime from = start.isBefore(moment) ? moment : start;
        List<Reservation> reservations = jdbc.sql("""
                SELECT l.lab_id, l.title, l.starts_at, l.ends_at, l.vcpus, l.memory_mib, l.disk_gib, false AS reclaiming
                FROM labs l WHERE l.pool_id = :pool AND l.status = 'APPROVED'
                  AND l.starts_at < :end AND l.ends_at > :from
                UNION ALL
                SELECT l.lab_id, l.title, CAST(:from AS timestamptz), CAST(:end AS timestamptz),
                       sum(a.vcpus), sum(a.memory_mib), sum(a.disk_gib), true
                FROM labs l JOIN assignments a USING (lab_id)
                WHERE l.pool_id = :pool AND a.status IN ('PROVISIONING','READY','RELEASING')
                  AND (l.status = 'CLOSING' OR (l.status = 'APPROVED' AND l.ends_at <= :now))
                GROUP BY l.lab_id
                ORDER BY starts_at, lab_id
                """).param("pool", pool.id()).param("from", from).param("end", end).param("now", moment)
                .query((rs, row) -> new Reservation(rs.getLong(1), rs.getString(2),
                        rs.getObject(3, OffsetDateTime.class), rs.getObject(4, OffsetDateTime.class),
                        new Size(rs.getInt(5), rs.getInt(6), rs.getInt(7)), rs.getBoolean(8))).list();

        // Group starts and ends at the same instant so adjacent reservations never overlap.
        var changes = new TreeMap<Instant, long[]>();
        for (Reservation reservation : reservations) {
            OffsetDateTime first = reservation.start().isAfter(from) ? reservation.start() : from;
            OffsetDateTime last = reservation.end().isBefore(end) ? reservation.end() : end;
            addChange(changes, first.toInstant(), reservation.size(), 1);
            addChange(changes, last.toInstant(), reservation.size(), -1);
        }
        long[] used = new long[3];
        long[] peak = new long[3];
        for (long[] change : changes.values()) {
            for (int i = 0; i < used.length; i++) {
                used[i] += change[i];
                peak[i] = Math.max(peak[i], used[i]);
            }
        }
        var capacity = pool.capacity();
        return new CapacityWindow(new Size((int) Math.max(0, capacity.vcpus() - peak[0]),
                (int) Math.max(0, capacity.memory() - peak[1]), (int) Math.max(0, capacity.disk() - peak[2])), reservations);
    }

    private static void addChange(TreeMap<Instant, long[]> changes, Instant instant, Size size, int direction) {
        long[] change = changes.computeIfAbsent(instant, key -> new long[3]);
        change[0] += (long) direction * size.vcpus();
        change[1] += (long) direction * size.memory();
        change[2] += (long) direction * size.disk();
    }

    private static String capacityShortage(Size requested, Size available) {
        String missing = shortages(requested.vcpus(), requested.memory(), requested.disk(), available);
        return missing.isEmpty() ? null : "요청 기간의 자원이 부족합니다. 부족량은 " + missing
                + "입니다. 실습 기간이나 자원 사양을 조정하세요.";
    }

    private static String shortages(long cpu, long memory, long disk, Size available) {
        var shortages = new ArrayList<String>(3);
        if (cpu > available.vcpus()) {
            shortages.add("vCPU " + (cpu - available.vcpus()));
        }
        if (memory > available.memory()) {
            shortages.add("메모리 " + ResourceUnits.toGib(memory - available.memory()).toPlainString() + " GiB");
        }
        if (disk > available.disk()) {
            shortages.add("디스크 " + (disk - available.disk()) + " GiB");
        }
        return String.join(", ", shortages);
    }

    @Transactional
    void assign(String instructor, long labId, List<Long> recipients, Size size) {
        assign(instructor, labId, recipients, size, false);
    }

    @Transactional
    void assign(String instructor, long labId, List<Long> recipients, Size size, boolean provision) {
        Lab lab = findLab(labId, true);
        requireInstructor(lab, instructor);
        OffsetDateTime moment = now();
        require(lab.status().equals("APPROVED") && lab.end().isAfter(moment), "승인된 실습에서 배정할 수 있습니다.");
        require(!provision || !moment.isBefore(lab.start()), "실습 시작 후에 VM을 즉시 생성할 수 있습니다.");
        require(recipients != null && !recipients.isEmpty(), "VM을 배정할 대상을 선택하세요.");
        var unique = new LinkedHashSet<>(recipients);
        require(unique.size() == recipients.size(), "같은 계정을 중복으로 선택할 수 없습니다.");
        Pool pool = findPool(lab.pool(), false);
        require(pool.accepting(), "이 서버는 신규 배정이 일시중지되어 있습니다.");
        require(size.follows(pool.step()), "1인당 사양이 자원 기본 단위와 맞지 않습니다.");
        jdbc.sql("SELECT course_id FROM courses WHERE course_id = ? FOR SHARE").param(lab.course()).query(Long.class).single();

        Size used = jdbc.sql("""
                SELECT COALESCE(sum(vcpus),0), COALESCE(sum(memory_mib),0), COALESCE(sum(disk_gib),0)
                FROM assignments WHERE lab_id = ? AND status IN ('OFFERED','PROVISIONING','READY','RELEASING')
                """).param(labId).query((rs, rn) -> new Size(rs.getInt(1), rs.getInt(2), rs.getInt(3))).single();
        require(size.fits(used, unique.size(), lab.size()), "실습의 남은 자원이 부족합니다.");

        List<Long> assignments = jdbc.sql(LAB_RECIPIENTS + """
                    INSERT INTO assignments (lab_id, student_id, vcpus, memory_mib, disk_gib)
                    SELECT :lab, r.user_id, :cpu, :memory, :disk FROM recipients r WHERE r.user_id IN (:selected)
                    ON CONFLICT (lab_id, student_id)
                      WHERE status IN ('OFFERED','PROVISIONING','READY','RELEASING') DO NOTHING
                    RETURNING assignment_id
                    """).param("lab", labId).param("course", lab.course()).param("selected", unique)
                    .param("cpu", size.vcpus()).param("memory", size.memory()).param("disk", size.disk()).query(Long.class).list();
        require(assignments.size() == unique.size(), "배정할 수 없는 계정이거나 이미 활성 배정이 있습니다. 배정 대상을 새로 확인하세요.");
        if (provision) assignments.forEach(this::startProvisioning);
        servers.audit(instructor, "STUDENT_ASSIGN", "실습 " + labId + " · " + unique.size() + "명");
    }

    @Transactional
    void respond(String student, long assignmentId, boolean accept) {
        Lab lab = findLab(findAssignment(assignmentId, false).lab(), true);
        Assignment assignment = findAssignment(assignmentId, true);
        require(assignment.owner().equals(student), "본인의 배정만 처리할 수 있습니다.");
        require(assignment.status().equals("OFFERED"), "이미 처리된 배정입니다.");
        if (!accept) {
            setAssignment(assignmentId, "DECLINED");
            return;
        }
        OffsetDateTime moment = now();
        require(lab.status().equals("APPROVED") && !moment.isBefore(lab.start()) && moment.isBefore(lab.end()),
                "실습 기간에만 수락할 수 있습니다.");
        startProvisioning(assignmentId);
    }

    private void startProvisioning(long assignmentId) {
        String publicKey = sshKeys.issue(assignmentId);
        setAssignment(assignmentId, "PROVISIONING");
        jdbc.sql("INSERT INTO vm_jobs (assignment_id, operation, ssh_public_key) VALUES (?, 'CREATE', ?)")
                .param(1, assignmentId).param(2, publicKey, java.sql.Types.VARCHAR).update();
    }

    @Transactional
    void power(String student, long assignmentId, String operation, boolean resetConfirmed, boolean mock) {
        require(List.of("START", "REBOOT", "RESET").contains(operation), "지원하는 VM 동작을 선택하세요.");
        require(!operation.equals("RESET") || resetConfirmed, "VM 초기화에서 작업 파일 삭제를 확인하세요.");
        Lab lab = findLab(findAssignment(assignmentId, false).lab(), true);
        Assignment assignment = findAssignment(assignmentId, true);
        require(assignment.owner().equals(student), "본인에게 배정된 VM만 제어할 수 있습니다.");
        require(assignment.status().equals("READY") && lab.status().equals("APPROVED")
                && !now().isBefore(lab.start()) && now().isBefore(lab.end()), "실습 중인 사용 가능 VM만 제어할 수 있습니다.");
        var vm = jdbc.sql("""
                SELECT CASE WHEN :mock OR v.power_checked_at >= now() - interval '2 minutes' THEN v.power_state END AS power_state,
                    COALESCE(s.power_supported AND s.last_seen >= now() - interval '2 minutes', false) AS available
                FROM vm_instances v JOIN assignments a USING (assignment_id) JOIN labs l USING (lab_id)
                JOIN resource_pools p USING (pool_id) JOIN proxmox_servers s USING (server_id)
                WHERE v.assignment_id = :id AND v.released_at IS NULL
                """).param("mock", mock).param("id", assignmentId)
                .query((row, index) -> new PowerTarget(row.getString(1), row.getBoolean(2))).optional()
                .orElseThrow(() -> new Rejected("배정된 VM을 찾을 수 없습니다."));
        require(mock || vm.available(), "VM 제어 서버와 연결을 기다리고 있습니다.");
        require(!jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM vm_jobs WHERE assignment_id = ? AND operation IN ('START','REBOOT','RESET')
                                AND status IN ('QUEUED','RUNNING','NEEDS_REVIEW'))
                """).param(assignmentId).query(Boolean.class).single(), "이전 VM 작업이 처리 중입니다.");
        String state = vm.state();
        require(!operation.equals("START") || !"RUNNING".equals(state), "이미 실행 중인 VM입니다.");
        require(!operation.equals("REBOOT") || "RUNNING".equals(state), "실행 중인 VM만 재부팅할 수 있습니다.");
        String publicKey = null;
        if (operation.equals("RESET")) {
            publicKey = jdbc.sql("SELECT ssh_public_key FROM vm_jobs WHERE assignment_id = ? AND operation = 'CREATE' AND ssh_public_key IS NOT NULL")
                    .param(assignmentId).query(String.class).optional().orElse(null);
            require(mock || publicKey != null, "이 배정에 저장된 SSH 공개 키가 없어 초기화할 수 없습니다. 담당자에게 문의하세요.");
        }
        jdbc.sql("INSERT INTO vm_jobs (assignment_id, operation, ssh_public_key) VALUES (?, ?, ?)")
                .param(1, assignmentId).param(2, operation).param(3, publicKey, java.sql.Types.VARCHAR).update();
        servers.audit(student, "VM_POWER_REQUEST", "배정 " + assignmentId + " · " + operation);
    }

    @Transactional
    void release(String actor, long assignmentId, boolean instructor) {
        release(actor, assignmentId, instructor, null);
    }

    @Transactional
    void release(String actor, long assignmentId, boolean instructor, Long expectedLab) {
        Lab lab = findLab(findAssignment(assignmentId, false).lab(), true);
        Assignment assignment = findAssignment(assignmentId, true);
        if (instructor) {
            requireInstructor(lab, actor);
            require(expectedLab == null || expectedLab == lab.id(), "이 실습의 배정만 회수할 수 있습니다.");
            cancelAssignedResources(assignment);
            closeIfEmpty(lab.id());
            return;
        } else {
            require(assignment.owner().equals(actor), "본인의 배정만 반납할 수 있습니다.");
        }
        if (assignment.status().equals("OFFERED")) {
            setAssignment(assignmentId, "DECLINED");
        } else {
            require(assignment.status().equals("READY"), "사용 가능한 VM만 회수할 수 있습니다.");
            queueRelease(assignmentId);
        }
    }

    @Transactional
    void cancelLab(String admin, long labId) {
        requireAdmin(admin);
        findPool(findLab(labId, false).pool(), true);
        Lab lab = findLab(labId, true);
        require(lab.status().equals("APPROVED"), "승인된 실습만 취소할 수 있습니다.");
        jdbc.sql("UPDATE labs SET cancelled_at = now() WHERE lab_id = ?").param(labId).update();
        beginClosing(labId);
        servers.audit(admin, "LAB_CANCEL", "실습 " + labId);
    }

    @Transactional
    void cancelAssignment(String admin, long labId, long assignmentId) {
        requireAdmin(admin);
        findLab(labId, true);
        Assignment assignment = findAssignment(assignmentId, false);
        require(assignment.lab() == labId, "이 실습의 배정만 취소할 수 있습니다.");
        cancelAssignedResources(assignment);
        closeIfEmpty(labId);
        servers.audit(admin, "ASSIGNMENT_CANCEL", "배정 " + assignmentId);
    }

    @Transactional
    void startClosing(long labId) {
        Lab lab = findLab(labId, true);
        if (lab.status().equals("APPROVED") && !lab.end().isAfter(now())) {
            beginClosing(labId);
        }
    }

    private void beginClosing(long labId) {
        jdbc.sql("UPDATE labs SET status = 'CLOSING' WHERE lab_id = ?").param(labId).update();
        jdbc.sql("""
                SELECT assignment_id FROM assignments
                WHERE lab_id = ? AND status IN ('OFFERED','PROVISIONING','READY') ORDER BY assignment_id
                """).param(labId).query(Long.class).list().forEach(id -> cancelAssignedResources(findAssignment(id, false)));
        closeIfEmpty(labId);
    }

    private void cancelAssignedResources(Assignment assignment) {
        long id = assignment.id();
        switch (assignment.status()) {
            case "OFFERED" -> setAssignment(id, "DECLINED");
            case "READY" -> queueRelease(id);
            case "PROVISIONING" -> {
                // Claiming a job and reserving a VMID is atomic. Only an unclaimed creation can be cancelled here.
                int cancelled = jdbc.sql("""
                        UPDATE vm_jobs SET status = 'CANCELLED', finished_at = now(), ssh_public_key = NULL
                        WHERE assignment_id = ? AND operation = 'CREATE' AND status = 'QUEUED' AND attempt = 0
                        """).param(id).update();
                if (cancelled == 1) {
                    jdbc.sql("DELETE FROM assignment_keys WHERE assignment_id = ?").param(id).update();
                    setAssignment(id, "DECLINED");
                } else {
                    setAssignment(id, "RELEASING");
                }
            }
            default -> throw new Rejected("수락 대기, 준비 중 또는 사용 가능한 배정만 취소할 수 있습니다.");
        }
    }

    void closeIfEmpty(long labId) {
        jdbc.sql("""
                UPDATE labs SET status = 'CLOSED' WHERE lab_id = :lab AND status = 'CLOSING' AND NOT EXISTS (
                    SELECT 1 FROM assignments WHERE lab_id = :lab
                    AND status IN ('OFFERED','PROVISIONING','READY','RELEASING'))
                """).param("lab", labId).update();
    }

    void queueRelease(long assignmentId) {
        setAssignment(assignmentId, "RELEASING");
        jdbc.sql("""
                UPDATE vm_jobs SET status = 'CANCELLED', finished_at = now(), ssh_public_key = NULL
                WHERE assignment_id = ? AND operation IN ('START','REBOOT','RESET') AND status = 'QUEUED' AND attempt = 0
                """).param(assignmentId).update();
        jdbc.sql("INSERT INTO vm_jobs (assignment_id, operation) VALUES (?, 'RELEASE')").param(assignmentId).update();
    }

    void setAssignment(long assignmentId, String status) {
        jdbc.sql("UPDATE assignments SET status = ? WHERE assignment_id = ?")
                .params(status, assignmentId).update();
    }

    Lab findLab(long id, boolean lock) {
        return jdbc.sql("""
                SELECT l.lab_id, l.course_id, l.pool_id, l.status, l.starts_at, l.ends_at,
                    l.vcpus, l.memory_mib, l.disk_gib, u.username
                FROM labs l JOIN courses c USING (course_id) JOIN app_users u ON u.user_id = c.instructor_id
                WHERE l.lab_id = ?
                """ + (lock ? "FOR UPDATE OF l" : ""))
                .param(id).query((rs, row) -> new Lab(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                        rs.getObject(5, OffsetDateTime.class), rs.getObject(6, OffsetDateTime.class),
                        new Size(rs.getInt(7), rs.getInt(8), rs.getInt(9)), rs.getString(10)))
                .optional().orElseThrow(() -> new Rejected("실습을 찾을 수 없습니다."));
    }

    Assignment findAssignment(long id, boolean lock) {
        return jdbc.sql("""
                SELECT a.assignment_id, a.lab_id, a.status, u.username
                FROM assignments a JOIN app_users u ON u.user_id = a.student_id WHERE a.assignment_id = ?
                """ + (lock ? "FOR UPDATE OF a" : ""))
                .param(id).query((rs, row) -> new Assignment(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4)))
                .optional().orElseThrow(() -> new Rejected("배정을 찾을 수 없습니다."));
    }

    private Pool findPool(long id, boolean lock) {
        return jdbc.sql("""
                SELECT p.pool_id, p.vcpu_capacity, p.memory_capacity_mib, p.disk_capacity_gib,
                    p.vcpu_step, p.memory_step_mib, p.disk_step_gib, p.server_id, s.accepting, %s AS health,
                    to_char(s.last_seen AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI:SS') AS last_seen_kst
                FROM resource_pools p JOIN proxmox_servers s USING (server_id) WHERE p.pool_id = ?
                """.formatted(ServerRegistry.HEALTH_STATUS) + (lock ? " FOR UPDATE OF p" : ""))
                .param(id).query((rs, row) -> new Pool(rs.getLong(1), new Size(rs.getInt(2), rs.getInt(3), rs.getInt(4)),
                        new Size(rs.getInt(5), rs.getInt(6), rs.getInt(7)), rs.getLong(8), rs.getBoolean(9),
                        rs.getString(10), rs.getString(11)))
                .optional().orElseThrow(() -> new Rejected("자원 풀을 찾을 수 없습니다."));
    }

    private static void requireInstructor(Lab lab, String user) {
        require(lab.instructor().equals(user), "담당 실습만 관리할 수 있습니다.");
    }

    private long requireAdmin(String user) {
        return jdbc.sql("SELECT user_id FROM app_users WHERE username = ? AND role = 'ADMIN'")
                .param(user).query(Long.class).optional().orElseThrow(() -> new Rejected("관리자 권한이 필요합니다."));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new Rejected(message);
    }

    OffsetDateTime now() { return OffsetDateTime.now(clock); }
}
