package edu.labpool;

import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class OperationalAlerts {
    record Alert(String tone, String title, String detail, String href, String action) {}

    private final JdbcClient jdbc;

    OperationalAlerts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Alert> admin(boolean mock) {
        var alerts = new ArrayList<Alert>();
        if (!mock) {
            alerts.addAll(jdbc.sql("""
                    SELECT display_name, to_char(last_seen AT TIME ZONE 'Asia/Seoul', 'MM-DD HH24:MI') AS last_seen_kst
                    FROM proxmox_servers s
                    WHERE (%s) = 'OFFLINE' AND (s.accepting OR EXISTS (
                        SELECT 1 FROM resource_pools p JOIN labs l USING (pool_id) JOIN assignments a USING (lab_id)
                        WHERE p.server_id = s.server_id AND a.status IN ('PROVISIONING', 'READY', 'RELEASING')
                    )) ORDER BY s.last_seen, s.server_id
                    """.formatted(ServerRegistry.HEALTH_STATUS)).query((row, index) -> new Alert("red",
                            row.getString("display_name") + " 연결 끊김", "마지막 응답 " + row.getString("last_seen_kst") + " KST",
                            "/admin#servers", "서버 관리")).list());
        }
        var delayed = jdbc.sql("""
                SELECT count(*) FROM vm_jobs j JOIN assignments a USING (assignment_id)
                WHERE j.operation = 'RELEASE' AND a.status = 'RELEASING'
                    AND (j.status = 'NEEDS_REVIEW' OR (j.status IN ('QUEUED', 'RUNNING')
                        AND j.created_at <= now() - interval '10 minutes'))
                """).query(Long.class).single();
        if (delayed > 0) {
            alerts.add(new Alert("orange", "VM 회수 지연 " + delayed + "건",
                    "10분을 넘겼거나 확인이 필요한 회수 작업이 있습니다.", "/admin#review", "작업 검토"));
        }
        return alerts;
    }

    List<Alert> instructor(String username) {
        return jdbc.sql("""
                SELECT l.lab_id, l.title, l.starts_at <= now() AS started,
                       to_char(l.starts_at AT TIME ZONE 'Asia/Seoul', 'HH24:MI') AS starts_kst,
                       batch.ready, greatest(COALESCE(l.planned_students, roster.enrolled), batch.active) AS expected
                FROM labs l JOIN courses c USING (course_id) JOIN app_users u ON u.user_id = c.instructor_id
                CROSS JOIN LATERAL (
                    SELECT count(*) FILTER (WHERE status = 'READY') AS ready, count(*) AS active FROM assignments a
                    WHERE a.lab_id = l.lab_id AND a.status IN ('OFFERED', 'PROVISIONING', 'READY')
                ) batch
                CROSS JOIN LATERAL (
                    SELECT count(*) AS enrolled FROM enrollments e WHERE e.course_id = c.course_id
                ) roster
                WHERE u.username = :username AND l.status = 'APPROVED' AND l.ends_at > now()
                      AND l.starts_at <= now() + interval '30 minutes'
                      AND batch.ready < greatest(COALESCE(l.planned_students, roster.enrolled), batch.active)
                ORDER BY l.starts_at, l.lab_id
                """).param("username", username).query((row, index) -> new Alert("orange",
                        row.getString("title") + (row.getBoolean("started") ? " · VM 준비 미완료" : " · 시작 임박"),
                        "시작 " + row.getString("starts_kst") + " KST · VM 준비 " + row.getLong("ready") + "/"
                                + row.getLong("expected") + "대", "/instructor/labs/" + row.getLong("lab_id"),
                        "배정 상세")).list();
    }
}
