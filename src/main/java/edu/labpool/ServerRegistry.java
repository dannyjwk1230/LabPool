package edu.labpool;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ServerRegistry {
    static final String HEALTH_STATUS = """
            CASE WHEN s.last_seen IS NULL THEN 'WAITING'
                 WHEN s.last_seen < now() - interval '2 minutes' THEN 'OFFLINE'
                 WHEN s.healthy THEN 'ONLINE' ELSE 'DEGRADED' END
            """;
    record Server(long id, String code, String domain, String tokenHash) {}
    record Registration(String code, String token) {}
    record Template(Integer vmid, String name) {}
    record VmState(Long assignment, Integer vmId, String state) {}
    record Heartbeat(String node, Boolean healthy, String detail, Long storageFreeGib, Integer freeVmids,
                     List<Template> templates, OffsetDateTime observedAt, List<VmState> vmStates) {}

    private final JdbcClient jdbc;
    private final SecureRandom random = new SecureRandom();

    ServerRegistry(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Server find(String code) {
        return jdbc.sql("SELECT server_id, code, vmid_domain, token_hash FROM proxmox_servers WHERE code = ?")
                .param(code).query((row, index) -> new Server(row.getLong(1), row.getString(2), row.getString(3), row.getString(4)))
                .optional().orElseThrow(() -> new LabService.Rejected("등록된 서버를 찾을 수 없습니다."));
    }

    List<Map<String, Object>> list() {
        return jdbc.sql("""
                SELECT s.server_id, s.code, s.display_name, s.vmid_domain, s.accepting, s.node_name, s.storage_free_gib,
                       s.health_detail, s.free_vmids, s.token_hash IS NOT NULL AS token_issued,
                       to_char(s.last_seen AT TIME ZONE 'Asia/Seoul', 'MM-DD HH24:MI:SS') AS last_seen_kst,
                       %s AS health,
                       count(DISTINCT p.pool_id) AS pool_count,
                       count(DISTINCT v.assignment_id) AS vm_count
                FROM proxmox_servers s
                LEFT JOIN resource_pools p ON p.server_id = s.server_id
                LEFT JOIN labs l USING (pool_id)
                LEFT JOIN assignments a USING (lab_id)
                LEFT JOIN vm_instances v ON v.assignment_id = a.assignment_id AND v.released_at IS NULL
                GROUP BY s.server_id ORDER BY s.server_id
                """.formatted(HEALTH_STATUS)).query().listOfRows();
    }

    List<Map<String, Object>> templates() {
        return jdbc.sql("""
                SELECT t.vmid, t.display_name, t.server_id, s.display_name AS server_name
                FROM server_templates t JOIN proxmox_servers s USING (server_id)
                WHERE t.ready AND s.accepting ORDER BY s.display_name, t.display_name, t.vmid
                """).query().listOfRows();
    }

    @Transactional
    Registration register(String admin, String code, String name, String domain, LabService.Size capacity) {
        requireAdmin(admin);
        code = code.strip();
        name = name.strip();
        domain = domain.isBlank() ? code : domain.strip();
        if (!validCode(code) || !validCode(domain) || name.isEmpty() || name.length() > 80) {
            throw new LabService.Rejected("서버 이름과 영문 서버 코드·VMID 범위를 확인하세요.");
        }
        if (!capacity.follows(new LabService.Size(1, 256, 1))) {
            throw new LabService.Rejected("용량은 양수로 입력하세요. 메모리는 0.25 GiB 단위입니다.");
        }
        String token = newToken();
        try {
            long id = jdbc.sql("""
                    INSERT INTO proxmox_servers (code, display_name, vmid_domain, token_hash)
                    VALUES (?, ?, ?, ?) RETURNING server_id
                    """).params(code, name, domain, hash(token)).query(Long.class).single();
            jdbc.sql("""
                    INSERT INTO resource_pools (server_id, pool_name, vcpu_capacity, memory_capacity_mib,
                        disk_capacity_gib, vcpu_step, memory_step_mib, disk_step_gib)
                    VALUES (?, ?, ?, ?, ?, 1, 256, 1)
                    """).params(id, name + " (" + code + ")", capacity.vcpus(), capacity.memory(), capacity.disk()).update();
        } catch (DuplicateKeyException failure) {
            throw new LabService.Rejected("이미 사용 중인 서버 코드 또는 자원 풀 이름입니다.");
        }
        audit(admin, "SERVER_REGISTER", code);
        return new Registration(code, token);
    }

    @Transactional
    Registration rotate(String admin, String code) {
        requireAdmin(admin);
        Server server = find(code);
        String token = newToken();
        jdbc.sql("UPDATE proxmox_servers SET token_hash = ?, last_seen = NULL, healthy = NULL WHERE server_id = ?")
                .params(hash(token), server.id()).update();
        audit(admin, "SERVER_ROTATE_TOKEN", code);
        return new Registration(code, token);
    }

    @Transactional
    void setAccepting(String admin, String code, boolean accepting) {
        requireAdmin(admin);
        Server server = find(code);
        jdbc.sql("UPDATE proxmox_servers SET accepting = ? WHERE server_id = ?").params(accepting, server.id()).update();
        audit(admin, accepting ? "SERVER_RESUME" : "SERVER_PAUSE", code);
    }

    @Transactional
    void heartbeat(Server server, Heartbeat data) {
        if (data.healthy() == null || data.storageFreeGib() != null && data.storageFreeGib() < 0
                || data.freeVmids() != null && (data.freeVmids() < 0 || data.freeVmids() > 1024)
                || Boolean.TRUE.equals(data.healthy()) && data.templates() == null
                || data.templates() != null && (data.templates().size() > 100
                || data.templates().stream().anyMatch(t -> t == null || t.vmid() == null || t.vmid() < 100
                || t.vmid() > 999_999_999 || t.name() == null || t.name().isBlank()))) {
            throw new LabService.Rejected("서버 점검 응답 형식이 올바르지 않습니다.");
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if (data.vmStates() != null && (data.observedAt() == null || data.observedAt().isAfter(now.plusSeconds(30))
                || data.observedAt().isBefore(now.minusMinutes(2)) || data.vmStates().size() > 1024
                || data.vmStates().stream().anyMatch(vm -> vm == null || vm.assignment() == null || vm.assignment() < 1
                    || vm.vmId() == null || vm.vmId() < 100 || vm.vmId() > 999_999_999
                    || !("RUNNING".equals(vm.state()) || "STOPPED".equals(vm.state()))))) {
            throw new LabService.Rejected("VM 상태 응답 형식이 올바르지 않습니다.");
        }
        jdbc.sql("""
                UPDATE proxmox_servers SET last_seen = now(), healthy = ?, node_name = left(?, 80),
                    health_detail = left(?, 300), storage_free_gib = ?, free_vmids = ?, power_supported = ? WHERE server_id = ?
                """).param(1, data.healthy()).param(2, data.node(), java.sql.Types.VARCHAR)
                .param(3, data.detail(), java.sql.Types.VARCHAR).param(4, data.storageFreeGib(), java.sql.Types.BIGINT)
                .param(5, data.freeVmids(), java.sql.Types.INTEGER).param(6, data.vmStates() != null).param(7, server.id()).update();
        if (data.vmStates() != null) {
            // A preceding observation may arrive after a VM operation completes.
            for (VmState vm : data.vmStates()) {
                jdbc.sql("""
                        UPDATE vm_instances v SET power_state = :state, power_checked_at = :seen
                        FROM assignments a JOIN labs l USING (lab_id) JOIN resource_pools p USING (pool_id)
                        WHERE v.assignment_id = a.assignment_id AND v.assignment_id = :assignment
                          AND v.external_vm_id = :vm AND v.released_at IS NULL AND p.server_id = :server AND a.status = 'READY'
                          AND (v.power_checked_at IS NULL OR v.power_checked_at < :seen)
                        """).param("state", vm.state()).param("seen", data.observedAt()).param("assignment", vm.assignment())
                        .param("vm", vm.vmId()).param("server", server.id()).update();
            }
        }
        if (data.templates() == null) return;
        jdbc.sql("UPDATE server_templates SET ready = false WHERE server_id = ?").param(server.id()).update();
        for (Template template : data.templates()) {
            jdbc.sql("""
                    INSERT INTO server_templates (server_id, vmid, display_name, ready) VALUES (?, ?, left(?, 100), true)
                    ON CONFLICT (server_id, vmid) DO UPDATE SET display_name = EXCLUDED.display_name, ready = true
                    """).params(server.id(), template.vmid(), template.name()).update();
        }
    }

    void audit(String actor, String action, String reference) {
        audit(actor, action, reference, null);
    }

    void audit(String actor, String action, String reference, String reason) {
        jdbc.sql("""
                INSERT INTO audit_events (actor, action, reference, reason)
                VALUES (left(?,120), ?, left(?,160), ?)
                """).param(1, actor).param(2, action).param(3, reference)
                .param(4, reason, java.sql.Types.VARCHAR).update();
    }

    private void requireAdmin(String actor) {
        boolean admin = jdbc.sql("SELECT EXISTS (SELECT 1 FROM app_users WHERE username = ? AND role = 'ADMIN')")
                .param(actor).query(Boolean.class).single();
        if (!admin) throw new LabService.Rejected("관리자 권한이 필요합니다.");
    }

    private static boolean validCode(String value) {
        return value.matches("[a-z][a-z0-9-]{1,31}");
    }

    private String newToken() {
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    static String hash(String token) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static boolean verify(Server server, String auth, String legacyToken) {
        if (!auth.startsWith("Bearer ")) return false;
        String expected = server.tokenHash();
        if (expected == null && server.code().equals("default") && legacyToken.length() >= 32) {
            expected = hash(legacyToken);
        }
        return expected != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                hash(auth.substring(7)).getBytes(StandardCharsets.US_ASCII));
    }
}
