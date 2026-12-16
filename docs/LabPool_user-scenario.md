# LabPool 사용자 시나리오

데이터베이스체제 프로젝트 · 최종 제출본 · 2026-12-16

LabPool은 수업별 실습 자원을 예약하고, 승인된 실습에 VM을 배정하는 웹 서비스다. 학교 서버의 웹앱과 PostgreSQL이 예약·배정 및 작업 상태를 관리하고, EC2의 작업 처리기가 Proxmox에서 VM을 생성하고 회수한다.

## 역할 및 유스케이스

| 역할 | 책임 |
| --- | --- |
| 최고관리자 | 수업·계정·서버 관리, 실습 승인·반려·취소, 실패 작업 재처리, 활동 기록 조회 |
| 실습담당자 | 수강생 명단 관리, 실습 요청, 담당자 본인과 수강생에게 VM 일괄 배정, 개별 회수 |
| 학생 | 본인 배정 수락·거절, SSH 접속, VM 전원 제어와 반납 |
| Proxmox 작업 처리기 | 서버 상태 보고, 대기 작업 선점, VM 처리 결과 반영 |

```plantuml
@startuml
left to right direction
actor "최고관리자" as Admin
actor "실습담당자" as Instructor
actor "학생" as Student
actor "VM 작업 처리기" as Worker
rectangle LabPool {
  usecase "수업·계정·서버 관리" as Manage
  usecase "요청 검토와 승인·반려" as Approve
  usecase "작업 검토와 활동 기록 조회" as Audit
  usecase "수강생 명단 관리" as Roster
  usecase "실습 요청" as Request
  usecase "VM 배정·회수" as Assign
  usecase "배정 수락과 SSH 접속" as Connect
  usecase "VM 반납과 전원 제어" as Return
  usecase "작업 선점과 결과 반영" as Queue
}
Admin --> Manage
Admin --> Approve
Admin --> Audit
Admin --> Assign
Instructor --> Roster
Instructor --> Request
Instructor --> Assign
Student --> Connect
Student --> Return
Worker --> Queue
@enduml
```

## 시나리오 1 · 실습 승인부터 VM 회수까지

**사전 조건**

담당 수업과 수강 명단, 사용 가능한 자원 풀과 템플릿을 등록한다. 즉시 생성은 실습이 시작된 이후 사용할 수 있다.

1. 실습담당자가 수업, 기간, 템플릿, 인원, 1인당 사양을 정한다. 화면에 총 요청량과 현재 잔여 자원이 표시된다.
2. 최고관리자가 요청을 열어 해당 기간의 예약을 확인하고 승인한다. 승인 시 `resource_pools`의 해당 행을 잠근 뒤 시간대가 겹치는 예약과 회수 중인 자원을 다시 계산한다.
3. 실습담당자가 담당자 본인과 학생 3명을 선택해 즉시 생성·배정한다. `assignments`와 생성용 `vm_jobs`가 같은 트랜잭션에서 생성된다. 일반 배정은 학생이 수락할 때 생성 작업이 등록된다.
4. EC2 작업 처리기가 작업과 VMID를 선점하고 Proxmox에서 KVM VM을 만든다. SSH가 준비되면 웹앱이 접속 정보와 상태를 반영한다.
5. 학생은 내 실습 VM에서 키와 명령어를 받아 SSH로 접속한다. 실습 종료나 관리자 취소 후에는 작업 처리기가 VM과 디스크를 회수한다. 회수 완료 후 앱이 배정 키를 삭제하고 VMID 및 자원 예약을 반환한다.

```mermaid
sequenceDiagram
    actor I as 실습담당자
    actor A as 최고관리자
    actor S as 학생
    participant P as 학교 웹앱
    participant D as PostgreSQL
    participant W as EC2 작업 처리기
    participant V as Proxmox
    I->>P: 실습 요청
    P->>D: 자원 검증 후 labs INSERT
    A->>P: 실습 승인
    P->>D: 트랜잭션 시작 및 자원 풀 행 잠금
    P->>D: 잔여 자원 재검사, labs UPDATE 및 활동 기록
    D-->>P: COMMIT
    I->>P: 즉시 생성·배정
    P->>D: assignments와 vm_jobs를 한 트랜잭션에서 INSERT
    W->>P: 작업 요청
    P->>D: 작업 선점 및 VMID 예약
    W->>V: 링크드 클론 생성 및 시작
    W->>P: SSH 준비 결과 보고
    P->>D: VM 접속 정보와 배정 상태 반영
    S->>P: 내 VM 접속 정보 조회
    S->>V: SSH 게이트웨이를 경유해 학생 VM 로그인
    A->>P: 시연 실습 취소
    P->>D: 회수 작업 등록
    W->>V: VM 종료 및 디스크 삭제
    W->>P: 삭제 확인 보고
    P->>D: 키 삭제, 배정과 VMID 회수 완료
```

## 시나리오 2 · 동시 승인과 자원 부족

한 풀에 1 vCPU만 남은 상태에서 각각 1 vCPU가 필요한 두 요청을 동시에 승인한다. 첫 트랜잭션이 풀의 행을 잠그고 승인한다. 두 번째 트랜잭션은 잠금이 풀린 뒤 새 예약량을 읽어 자원 부족을 확인한다. 두 번째 실습은 승인 요청 상태를 유지하고, 보류 사유와 `LAB_APPROVAL_HELD` 이벤트를 남긴다. 실제 운영에서 서버가 연결되지 않은 경우에도 종료 시각 이전이고 자원이 충분하면 승인할 수 있다. VM 생성은 서버가 작업을 가져갈 때 시작된다.

## 시나리오 3 · 검증 실패와 롤백

- 자원 풀과 맞지 않는 단위로 요청하면 입력 오류를 표시하고 실습을 저장하지 않는다.
- 유효한 학생과 유효하지 않은 배정 대상을 한 번에 보내면 INSERT 결과 수를 검증한다. 일부가 먼저 삽입됐더라도 전체 배정 트랜잭션을 되돌린다.
- VM 생성이나 회수 실패는 작업 검토에 남긴다. 재처리는 예약한 VMID와 VM 소유권을 확인한다. 회수 실패 상태에서는 예약을 유지한다.

## 테이블과 무결성

[ERD PDF](LabPool_erd.pdf)에 12개 업무 테이블의 관계와 전체 컬럼을 표기했다. DDL은 [Flyway V1–V12](../src/main/resources/db/migration)에 있다. 요구사항·기능·함수·SQL·테스트 추적표는 [명세 XLSX](LabPool_spec.xlsx)에 있다.

- `app_users`와 `courses`의 다대다 수강 관계는 `enrollments(course_id, student_id)`로 나타낸다. 3NF를 기준으로 수업 정보, 실습 예약, 참여자별 배정, VM 작업 이력을 분리한다. 실습 제목은 `labs`에, 학생 이름은 `app_users`에 저장하고 배정에서는 키로 참조한다. 활동 기록의 수행자와 대상 문자열은 당시 기록을 보존하기 위해 별도로 저장한다.
- 시작·종료 순서, 양수 자원, 허용 상태는 `CHECK`로 검증한다. PK와 FK로 참조를 보존하며, 조건부 UNIQUE로 활성 배정의 실습·학생 중복 및 VMID 도메인 내 활성 번호 중복을 막는다. 회수 완료 시각과 아직 준비되지 않은 SSH 정보 등은 NULL로 표현한다.
- DB 기본 격리 수준인 READ COMMITTED에서 승인과 배정은 명시적 행 잠금으로 경합을 제어한다. 작업 선점은 트랜잭션 범위 advisory lock과 `FOR UPDATE SKIP LOCKED`를 사용한다. 작업이 경합하면 큐에 남겨 다음 선점 때 처리한다. 활동 기록 페이지는 count와 결과 조회에 REPEATABLE READ를 사용한다.
- Spring JDBC의 명명 파라미터 또는 `?` 바인딩으로 SQL 값을 전달한다. 시간대 예약, 작업 선점, 활동 기록에 인덱스를 둔다. 격리 DB에서 `EXPLAIN (ANALYZE, BUFFERS)`를 실행한 결과 최근 활동 20건 조회는 `audit_events_by_time` 인덱스 스캔을 선택했다. 실습 26행에서 기간이 겹치는 승인 예약을 조회한 계획은 순차 스캔을 선택했다.

## 실행과 검증

- [로컬 실행과 초기 계정 설정](../README.md#로컬-실행), [학교 서버·EC2 배포](install.md), [역할별 운영 및 예외 대응](operations.md)
- 격리 PostgreSQL에서 `mvn -B verify` 통합 테스트 23건 통과. 신규 테스트 스키마에 V1–V12 적용 완료.
- `python -m unittest discover -s scripts -p test_proxmox_worker.py` 18건 통과.
- 운영 검증에서 동일 사양 VM 4대의 SSH 준비 시간은 전체 복제 순차 439.85초, 링크드 클론 순차 103.11초, 링크드 클론 병렬 32.44초였다. 최종 시연 촬영에서는 학생 SSH 접속 및 VM 4대 회수, VM·디스크·접속 키 제거와 자원 풀 예약량 복귀를 확인했다.

과제는 1인 프로젝트다. 설계, 구현, 검증 및 발표 자료를 LabPool 팀의 단일 작업 범위로 관리한다.
