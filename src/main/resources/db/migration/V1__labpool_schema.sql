CREATE TABLE app_users (
    user_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    username text NOT NULL UNIQUE CHECK (length(trim(username)) > 0),
    display_name text NOT NULL CHECK (length(trim(display_name)) > 0),
    password_hash text NOT NULL,
    role text NOT NULL CHECK (role IN ('ADMIN', 'INSTRUCTOR', 'STUDENT'))
);

CREATE TABLE courses (
    course_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    course_code text NOT NULL UNIQUE,
    course_name text NOT NULL,
    instructor_id bigint NOT NULL REFERENCES app_users (user_id)
);

CREATE TABLE enrollments (
    course_id bigint NOT NULL REFERENCES courses (course_id),
    student_id bigint NOT NULL REFERENCES app_users (user_id),
    PRIMARY KEY (course_id, student_id)
);

CREATE TABLE resource_pools (
    pool_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    pool_name text NOT NULL UNIQUE,
    vcpu_capacity integer NOT NULL CHECK (vcpu_capacity > 0),
    memory_capacity_mib integer NOT NULL CHECK (memory_capacity_mib > 0),
    disk_capacity_gib integer NOT NULL CHECK (disk_capacity_gib > 0),
    vcpu_step integer NOT NULL CHECK (vcpu_step > 0),
    memory_step_mib integer NOT NULL CHECK (memory_step_mib > 0),
    disk_step_gib integer NOT NULL CHECK (disk_step_gib > 0)
);

CREATE TABLE labs (
    lab_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    course_id bigint NOT NULL REFERENCES courses (course_id),
    pool_id bigint NOT NULL REFERENCES resource_pools (pool_id),
    title text NOT NULL CHECK (length(trim(title)) BETWEEN 1 AND 120),
    starts_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL,
    vcpus integer NOT NULL CHECK (vcpus > 0),
    memory_mib integer NOT NULL CHECK (memory_mib > 0),
    disk_gib integer NOT NULL CHECK (disk_gib > 0),
    status text NOT NULL DEFAULT 'REQUESTED'
        CHECK (status IN ('REQUESTED', 'APPROVED', 'REJECTED', 'CLOSING', 'CLOSED')),
    decided_by bigint REFERENCES app_users (user_id),
    decided_at timestamptz,
    CHECK (ends_at > starts_at),
    CHECK ((decided_by IS NOT NULL) = (decided_at IS NOT NULL)),
    CHECK (status NOT IN ('APPROVED', 'REJECTED', 'CLOSING', 'CLOSED') OR decided_by IS NOT NULL)
);

CREATE TABLE assignments (
    assignment_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    lab_id bigint NOT NULL REFERENCES labs (lab_id),
    student_id bigint NOT NULL REFERENCES app_users (user_id),
    vcpus integer NOT NULL CHECK (vcpus > 0),
    memory_mib integer NOT NULL CHECK (memory_mib > 0),
    disk_gib integer NOT NULL CHECK (disk_gib > 0),
    status text NOT NULL DEFAULT 'OFFERED'
        CHECK (status IN ('OFFERED', 'PROVISIONING', 'READY', 'RELEASING', 'DECLINED', 'RELEASED')),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX assignments_one_active_per_student
    ON assignments (lab_id, student_id)
    WHERE status IN ('OFFERED', 'PROVISIONING', 'READY', 'RELEASING');
CREATE INDEX assignments_by_student ON assignments (student_id, created_at DESC);
CREATE INDEX labs_by_course ON labs (course_id, starts_at DESC);
CREATE INDEX labs_pool_period ON labs (pool_id, starts_at, ends_at) WHERE status = 'APPROVED';

CREATE TABLE vm_instances (
    assignment_id bigint PRIMARY KEY REFERENCES assignments (assignment_id),
    external_vm_id integer NOT NULL UNIQUE CHECK (external_vm_id > 0),
    ssh_host text,
    ssh_port integer CHECK (ssh_port BETWEEN 1 AND 65535),
    ssh_user text,
    CHECK ((ssh_host IS NULL AND ssh_port IS NULL AND ssh_user IS NULL)
        OR (ssh_host IS NOT NULL AND ssh_port IS NOT NULL AND ssh_user IS NOT NULL))
);

CREATE TABLE vm_jobs (
    job_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    assignment_id bigint NOT NULL REFERENCES assignments (assignment_id),
    operation text NOT NULL CHECK (operation IN ('CREATE', 'RELEASE')),
    status text NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED', 'RUNNING', 'DONE', 'NEEDS_REVIEW')),
    ssh_public_key text,
    created_at timestamptz NOT NULL DEFAULT now(),
    claimed_at timestamptz,
    finished_at timestamptz,
    UNIQUE (assignment_id, operation)
);

CREATE INDEX vm_jobs_queue ON vm_jobs (job_id) WHERE status = 'QUEUED';

CREATE TABLE assignment_keys (
    assignment_id bigint PRIMARY KEY REFERENCES assignments (assignment_id),
    encrypted_pem bytea NOT NULL
);
