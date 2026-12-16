package edu.labpool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

@Service
class CourseDirectory {
    static final int MAX_ROSTER_BYTES = 64 * 1024;
    private record Student(long id, String username) {}

    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final ServerRegistry servers;

    CourseDirectory(JdbcClient jdbc, PasswordEncoder passwords, ServerRegistry servers) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.servers = servers;
    }

    List<Map<String, Object>> instructors() {
        return jdbc.sql("""
                SELECT user_id, username, display_name FROM app_users
                WHERE role = 'INSTRUCTOR' ORDER BY display_name, username
                """).query().listOfRows();
    }

    List<Map<String, Object>> courses() {
        return jdbc.sql("""
                SELECT c.course_code, c.course_name, u.display_name AS instructor_name, count(e.student_id) AS student_count
                FROM courses c JOIN app_users u ON u.user_id = c.instructor_id
                LEFT JOIN enrollments e USING (course_id)
                GROUP BY c.course_id, u.display_name ORDER BY c.course_code
                """).query().listOfRows();
    }

    @Transactional
    void createAccount(String admin, String username, String name, String role, String password) {
        requireAdmin(admin);
        username = username.strip();
        name = name.strip();
        require(validUsername(username) && !name.isEmpty() && name.length() <= 80, "계정 아이디와 표시 이름을 확인하세요.");
        require(List.of("INSTRUCTOR", "STUDENT").contains(role), "실습담당자 또는 학생 역할을 선택하세요.");
        require(password.length() >= 12 && password.getBytes(StandardCharsets.UTF_8).length <= 72,
                "비밀번호는 12자 이상, UTF-8 기준 72바이트 이내로 입력하세요.");
        try {
            jdbc.sql("INSERT INTO app_users (username, display_name, role, password_hash) VALUES (?, ?, ?, ?)")
                    .params(username, name, role, passwords.encode(password)).update();
        } catch (DuplicateKeyException duplicate) {
            throw new LabService.Rejected("이미 등록된 아이디입니다.");
        }
        servers.audit(admin, "ACCOUNT_CREATE", username);
    }

    @Transactional
    void createCourse(String admin, String code, String name, long instructor) {
        requireAdmin(admin);
        code = code.strip();
        name = name.strip();
        require(code.matches("[A-Za-z0-9_-]{2,32}") && !name.isEmpty() && name.length() <= 100,
                "수업 코드와 수업 이름을 확인하세요.");
        try {
            int inserted = jdbc.sql("""
                    INSERT INTO courses (course_code, course_name, instructor_id)
                    SELECT ?, ?, user_id FROM app_users WHERE user_id = ? AND role = 'INSTRUCTOR'
                    """).params(code, name, instructor).update();
            require(inserted == 1, "등록된 실습담당자를 선택하세요.");
        } catch (DuplicateKeyException duplicate) {
            throw new LabService.Rejected("이미 사용 중인 수업 코드입니다.");
        }
        servers.audit(admin, "COURSE_CREATE", code);
    }

    @Transactional
    String importRoster(String instructor, long course, MultipartFile file, boolean apply) {
        requireCourse(instructor, course, apply);
        var usernames = readUsernames(file);
        var students = jdbc.sql("""
                SELECT user_id, username FROM app_users WHERE username IN (:names) AND role = 'STUDENT'
                """).param("names", usernames).query((row, index) -> new Student(row.getLong(1), row.getString(2))).list();
        var unknown = new LinkedHashSet<>(usernames);
        students.forEach(student -> unknown.remove(student.username()));
        require(unknown.isEmpty(), "등록되지 않은 학생 아이디를 확인하세요. " + String.join(", ", unknown.stream().limit(5).toList()));
        var enrolled = new HashSet<>(jdbc.sql("SELECT student_id FROM enrollments WHERE course_id = ?")
                .param(course).query(Long.class).list());
        if (!apply) {
            long newCount = students.stream().filter(student -> !enrolled.contains(student.id())).count();
            return "명단 검증 완료 · 신규 " + newCount + "명 · 기존 " + (students.size() - newCount) + "명";
        }
        int inserted = 0;
        for (Student student : students) {
            if (!enrolled.contains(student.id())) {
                inserted += jdbc.sql("INSERT INTO enrollments (course_id, student_id) VALUES (?, ?) ON CONFLICT DO NOTHING")
                        .params(course, student.id()).update();
            }
        }
        servers.audit(instructor, "ROSTER_IMPORT", "수업 " + course + " · 신규 " + inserted + "명");
        return "명단 등록 완료 · 신규 " + inserted + "명 · 기존 " + (students.size() - inserted) + "명";
    }

    List<Map<String, Object>> enrolled(String instructor, long course) {
        requireCourse(instructor, course, false);
        return jdbc.sql("""
                SELECT u.user_id, u.username, u.display_name,
                    EXISTS (SELECT 1 FROM assignments a JOIN labs l USING (lab_id)
                        WHERE l.course_id = e.course_id AND a.student_id = e.student_id
                        AND a.status IN ('OFFERED','PROVISIONING','READY','RELEASING')) AS active_assignment
                FROM enrollments e JOIN app_users u ON u.user_id = e.student_id
                WHERE e.course_id = ? ORDER BY u.display_name, u.username
                """).param(course).query().listOfRows();
    }

    @Transactional
    void addStudent(String instructor, long course, String username) {
        requireCourse(instructor, course, true);
        username = username.strip();
        require(validUsername(username), "학생 계정 아이디를 확인하세요.");
        long student = jdbc.sql("SELECT user_id FROM app_users WHERE username = ? AND role = 'STUDENT'")
                .param(username).query(Long.class).optional()
                .orElseThrow(() -> new LabService.Rejected("등록된 학생 계정을 찾을 수 없습니다."));
        int added = jdbc.sql("INSERT INTO enrollments (course_id, student_id) VALUES (?, ?) ON CONFLICT DO NOTHING")
                .params(course, student).update();
        require(added == 1, "이미 이 수업에 등록된 학생입니다.");
        servers.audit(instructor, "ROSTER_ADD", "수업 " + course + " · 학생 " + username);
    }

    @Transactional
    void removeStudent(String instructor, long course, long student) {
        requireCourse(instructor, course, true);
        boolean active = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM assignments a JOIN labs l USING (lab_id)
                WHERE l.course_id = ? AND a.student_id = ? AND a.status IN ('OFFERED','PROVISIONING','READY','RELEASING'))
                """).params(course, student).query(Boolean.class).single();
        require(!active, "활성 배정을 모두 회수한 뒤 수강생을 삭제할 수 있습니다.");
        int removed = jdbc.sql("DELETE FROM enrollments WHERE course_id = ? AND student_id = ?")
                .params(course, student).update();
        require(removed == 1, "이 수업에 등록된 학생을 찾을 수 없습니다.");
        servers.audit(instructor, "ROSTER_REMOVE", "수업 " + course + " · 학생 " + student);
    }

    private void requireCourse(String instructor, long course, boolean lock) {
        boolean owns = jdbc.sql("""
                SELECT c.course_id FROM courses c JOIN app_users u ON u.user_id = c.instructor_id
                WHERE c.course_id = ? AND u.username = ? AND u.role = 'INSTRUCTOR'
                """ + (lock ? "FOR UPDATE OF c" : ""))
                .params(course, instructor).query(Long.class).optional().isPresent();
        require(owns, "담당 수업만 관리할 수 있습니다.");
    }

    private static List<String> readUsernames(MultipartFile file) {
        require(file != null && !file.isEmpty(), "학생 아이디가 담긴 CSV 파일을 선택하세요.");
        require(file.getSize() <= MAX_ROSTER_BYTES, "CSV 파일은 64 KiB 이하로 올리세요.");
        String contents;
        try {
            contents = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.getBytes())).toString();
        } catch (CharacterCodingException failure) {
            throw new LabService.Rejected("UTF-8로 저장한 CSV 파일을 사용하세요.");
        } catch (IOException failure) {
            throw new LabService.Rejected("CSV 파일을 읽을 수 없습니다.");
        }
        List<String> lines = contents.replaceFirst("^\uFEFF", "").lines().toList();
        require(!lines.isEmpty() && column(lines.getFirst()).equals("username"), "첫 줄에 username 제목을 입력하세요.");
        var names = new LinkedHashSet<String>();
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) continue;
            String username = column(lines.get(i));
            require(validUsername(username), (i + 1) + "행에는 학생 아이디 하나만 입력하세요.");
            require(names.add(username), (i + 1) + "행에 중복 아이디가 있습니다.");
            require(names.size() <= 500, "한 파일에는 학생을 500명까지 등록할 수 있습니다.");
        }
        require(!names.isEmpty(), "명단에 학생 아이디를 한 명 이상 입력하세요.");
        return List.copyOf(names);
    }

    private static String column(String line) {
        String value = line.strip();
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1) : value;
    }

    private static boolean validUsername(String username) {
        return username.matches("[A-Za-z0-9][A-Za-z0-9._-]{2,47}");
    }

    private void requireAdmin(String username) {
        require(jdbc.sql("SELECT EXISTS (SELECT FROM app_users WHERE username = ? AND role = 'ADMIN')")
                .param(username).query(Boolean.class).single(), "관리자 권한이 필요합니다.");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new LabService.Rejected(message);
    }
}
