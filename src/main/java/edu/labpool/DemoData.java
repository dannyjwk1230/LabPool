package edu.labpool;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class DemoData implements ApplicationRunner {
    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final Environment environment;

    DemoData(JdbcClient jdbc, PasswordEncoder encoder, Environment environment) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.environment = environment;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        String password = environment.getProperty("LABPOOL_DEMO_PASSWORD", "");
        if (password.isEmpty()) return;
        if (password.length() < 12) throw new IllegalArgumentException("LABPOOL_DEMO_PASSWORD requires 12 characters");
        for (String[] user : new String[][]{
                {"admin", "실습 관리자", "ADMIN"}, {"instructor", "데이터베이스 담당자", "INSTRUCTOR"},
                {"student1", "김하늘", "STUDENT"}, {"student2", "박가람", "STUDENT"},
                {"student3", "이새봄", "STUDENT"}}) {
            jdbc.sql("""
                    INSERT INTO app_users (username, display_name, role, password_hash) VALUES (?, ?, ?, ?)
                    ON CONFLICT (username) DO NOTHING
                    """).params(user[0], user[1], user[2], encoder.encode(password)).update();
        }
        jdbc.sql("""
                INSERT INTO courses (course_code, course_name, instructor_id)
                SELECT 'DB101', '데이터베이스 시스템', user_id FROM app_users WHERE username = 'instructor'
                ON CONFLICT (course_code) DO NOTHING
                """).update();
        jdbc.sql("""
                INSERT INTO enrollments (course_id, student_id)
                SELECT c.course_id, u.user_id FROM courses c CROSS JOIN app_users u
                WHERE c.course_code = 'DB101' AND u.username IN ('student1', 'student2', 'student3')
                ON CONFLICT DO NOTHING
                """).update();
        jdbc.sql("""
                INSERT INTO resource_pools (pool_name, vcpu_capacity, memory_capacity_mib, disk_capacity_gib,
                    vcpu_step, memory_step_mib, disk_step_gib)
                VALUES ('LabPool', ?, ?, ?, 1, 1024, 5) ON CONFLICT (pool_name) DO NOTHING
                """).params(environment.getProperty("LABPOOL_POOL_VCPU", Integer.class, 6),
                environment.getProperty("LABPOOL_POOL_RAM_MIB", Integer.class, 16384),
                environment.getProperty("LABPOOL_POOL_DISK_GIB", Integer.class, 100)).update();
    }
}
