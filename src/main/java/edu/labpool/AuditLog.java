package edu.labpool;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class AuditLog {
    enum Period {
        LAST_24_HOURS("최근 24시간"),
        LAST_7_DAYS("최근 7일"),
        LAST_30_DAYS("최근 30일"),
        ALL("전체 기간"),
        CUSTOM("직접 지정");

        private final String label;

        Period(String label) { this.label = label; }

        public String label() { return label; }

        static Period fromFilter(String value) {
            return Arrays.stream(values()).filter(period -> period.name().equals(value)).findFirst().orElse(LAST_7_DAYS);
        }
    }

    record Query(String auditPeriod, String auditFrom, String auditTo, String auditAction,
                 String auditActor, String auditTarget, Long auditPage) {}
    record Filters(Period period, String from, String to, String action, String actor, String target) {}
    record Page(Filters filters, List<Period> periods, List<String> actions, List<Map<String, Object>> rows,
                long number, long pages, long total, String error) {}

    private record DateRange(OffsetDateTime from, OffsetDateTime until) {}
    private record Target(String kind, Long id) {}

    private static final ZoneId KOREA = ZoneId.of("Asia/Seoul");
    private static final int PAGE_SIZE = 20;
    private static final Pattern TARGET_ID = Pattern.compile("^(실습|배정|작업|수업)\\s+([0-9]{1,19})$");

    private static final String FILTERED_EVENTS = """
            WITH filtered AS (
                SELECT e.event_id, e.occurred_at, e.actor, e.action, e.reference, e.reason,
                       l.lab_id, COALESCE(l.title, c.course_name) AS target_name
                FROM audit_events e
                LEFT JOIN LATERAL (
                    SELECT parts[1] AS kind,
                           CASE WHEN parts[2]::numeric <= 9223372036854775807 THEN parts[2]::bigint END AS id
                    FROM (SELECT regexp_match(e.reference, '^(실습|배정|작업|수업) ([0-9]{1,19})($| · )') AS parts) parsed
                ) ref ON true
                LEFT JOIN vm_jobs j ON ref.kind = '작업' AND j.job_id = ref.id
                LEFT JOIN assignments a ON a.assignment_id = CASE WHEN ref.kind = '배정' THEN ref.id ELSE j.assignment_id END
                LEFT JOIN labs l ON l.lab_id = CASE WHEN ref.kind = '실습' THEN ref.id ELSE a.lab_id END
                LEFT JOIN courses c ON c.course_id = CASE WHEN ref.kind = '수업' THEN ref.id ELSE l.course_id END
                    OR (e.action = 'COURSE_CREATE' AND c.course_code = e.reference)
                WHERE (CAST(:from AS timestamptz) IS NULL OR e.occurred_at >= :from)
                    AND (CAST(:until AS timestamptz) IS NULL OR e.occurred_at < :until)
                    AND (:action = '' OR e.action = :action)
                    AND (:actor = '' OR strpos(lower(e.actor), lower(:actor)) > 0)
                    AND (:target = '' OR (
                        CAST(:targetId AS bigint) IS NULL AND (
                            strpos(lower(e.reference), lower(:target)) > 0
                            OR strpos(lower(l.title), lower(:target)) > 0
                            OR strpos(lower(c.course_name), lower(:target)) > 0
                            OR strpos(lower(c.course_code), lower(:target)) > 0
                        )
                    ) OR (
                        lower(l.title) = lower(:target) OR lower(c.course_name) = lower(:target)
                        OR (ref.kind = :targetKind AND ref.id = :targetId)
                        OR :targetKind = '실습' AND l.lab_id = :targetId
                        OR :targetKind = '배정' AND a.assignment_id = :targetId
                        OR :targetKind = '수업' AND c.course_id = :targetId
                    ))
            )
            """;

    private final JdbcClient jdbc;
    private final Clock clock = Clock.system(KOREA);

    AuditLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page search(Query query) {
        var filters = new Filters(Period.fromFilter(query.auditPeriod()), trim(query.auditFrom()), trim(query.auditTo()),
                trim(query.auditAction()), trim(query.auditActor()), trim(query.auditTarget()));
        var actions = jdbc.sql("SELECT DISTINCT action FROM audit_events ORDER BY action").query(String.class).list();
        var periods = List.of(Period.values());
        DateRange range;
        try {
            range = dates(filters, OffsetDateTime.now(clock));
        } catch (DateTimeParseException invalid) {
            return new Page(filters, periods, actions, List.of(), 1, 1, 0, "기간을 올바른 날짜로 입력하세요.");
        } catch (IllegalArgumentException invalid) {
            return new Page(filters, periods, actions, List.of(), 1, 1, 0, invalid.getMessage());
        }
        Target target = targetOf(filters.target());
        long total = filtered("SELECT count(*) FROM filtered", filters, range, target).query(Long.class).single();
        long pages = Math.max(1, Math.ceilDiv(total, PAGE_SIZE));
        long page = Math.clamp(query.auditPage() == null ? 1L : query.auditPage(), 1, pages);
        var rows = filtered("""
                SELECT event_id, to_char(occurred_at AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI:SS') AS occurred_kst,
                       actor, action, reference, reason, lab_id, target_name
                FROM filtered ORDER BY occurred_at DESC, event_id DESC LIMIT :limit OFFSET :offset
                """, filters, range, target).param("limit", PAGE_SIZE).param("offset", (page - 1) * PAGE_SIZE)
                .query().listOfRows();
        return new Page(filters, periods, actions, rows, page, pages, total, null);
    }

    private JdbcClient.StatementSpec filtered(String select, Filters filters, DateRange range, Target target) {
        return jdbc.sql(FILTERED_EVENTS + select)
                .param("from", range.from(), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("until", range.until(), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("action", filters.action()).param("actor", filters.actor()).param("target", filters.target())
                .param("targetId", target.id(), java.sql.Types.BIGINT).param("targetKind", target.kind(), java.sql.Types.VARCHAR);
    }

    private static DateRange dates(Filters filters, OffsetDateTime now) {
        LocalDate today = now.toLocalDate();
        return switch (filters.period()) {
            case LAST_24_HOURS -> new DateRange(now.minusHours(24), now);
            case LAST_7_DAYS -> new DateRange(midnight(today.minusDays(6)), midnight(today.plusDays(1)));
            case LAST_30_DAYS -> new DateRange(midnight(today.minusDays(29)), midnight(today.plusDays(1)));
            case ALL -> new DateRange(null, null);
            case CUSTOM -> {
                if (filters.from().isEmpty() && filters.to().isEmpty()) {
                    throw new IllegalArgumentException("시작일 또는 종료일을 입력하세요.");
                }
                LocalDate from = customDate(filters.from());
                LocalDate to = customDate(filters.to());
                if (from != null && to != null && to.isBefore(from)) {
                    throw new IllegalArgumentException("종료일을 시작일과 같거나 이후로 선택하세요.");
                }
                yield new DateRange(from == null ? null : midnight(from), to == null ? null : midnight(to.plusDays(1)));
            }
        };
    }

    private static LocalDate customDate(String value) {
        if (value.isEmpty()) return null;
        LocalDate date = LocalDate.parse(value);
        if (date.getYear() < 1 || date.getYear() > 9999) {
            throw new IllegalArgumentException("기간을 올바른 날짜로 입력하세요.");
        }
        return date;
    }

    private static Target targetOf(String value) {
        var matcher = TARGET_ID.matcher(value);
        if (matcher.matches()) {
            try {
                return new Target(matcher.group(1), Long.parseLong(matcher.group(2)));
            } catch (NumberFormatException outOfRange) {
                // Out-of-range numbers can still be part of a free-text reference.
            }
        }
        return new Target(null, null);
    }

    private static OffsetDateTime midnight(LocalDate date) {
        return date.atStartOfDay(KOREA).toOffsetDateTime();
    }

    private static String trim(String value) {
        return value == null ? "" : value.strip();
    }
}
