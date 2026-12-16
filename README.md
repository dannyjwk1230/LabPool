# LabPool

수업 실습의 CPU·RAM·디스크를 예약하고, 담당자가 여러 Proxmox 서버 중 선택한 서버에 학생 VM을 배정하는 PostgreSQL 웹앱이다. 세 역할의 승인·배정·수락·반납 흐름을 로컬 모의 VM에서 실행할 수 있다.

[물리 서버·클라우드 설치](docs/install.md) · [역할별 대시보드와 예외 대응](docs/operations.md)

## 최종 제출 문서

- [사용자 시나리오와 트랜잭션](docs/LabPool_user-scenario.md)
- [ERD 및 데이터 사전](docs/LabPool_erd.pdf)
- [요구사항·기능·함수·SQL·테스트 명세](docs/LabPool_spec.xlsx)

2026년 12월 16일 격리 PostgreSQL 통합 테스트 23건과 Proxmox 작업 처리기 테스트 18건을 통과했다. Flyway V1–V12를 신규 테스트 스키마에 적용했다.

## 로컬 실행

Java 21, Maven 3.9, PostgreSQL 16 이상을 사용한다. 비어 있는 개발 DB를 준비한 뒤 환경변수를 설정한다. Flyway는 지정한 스키마에 LabPool 테이블을 생성한다.

| 환경변수 | 값 |
| --- | --- |
| `LABPOOL_DB_URL` | PostgreSQL JDBC 주소. 예를 들어 `jdbc:postgresql://127.0.0.1:55432/labpool` |
| `LABPOOL_DB_USER`, `LABPOOL_DB_PASSWORD` | 개발 DB 인증정보 |
| `LABPOOL_DB_SCHEMA` | 기본값 `labpool`. DB 계정에 이 스키마를 만들거나 사용할 권한이 필요하다. |
| `LABPOOL_DEMO_PASSWORD` | 시연 계정에 넣을 12자 이상의 초기 비밀번호. 계정 생성 후 변경해도 기존 DB 비밀번호는 자동 변경되지 않는다. |
| `LABPOOL_PROVIDER` | `mock`에서 로컬 모의 VM 사용. `proxmox`에서 외부 작업 처리기가 작업을 가져간다. |
| `LABPOOL_ADMIN_USERNAME`, `LABPOOL_ADMIN_PASSWORD` | 시연 데이터를 쓰지 않을 때 최초 관리자 계정을 생성하는 선택 설정 |
| `PORT`, `LABPOOL_BIND` | 기본값 `8080`, `127.0.0.1` |

```text
mvn -B verify
java -jar target/labpool-0.1.0.jar
```

`LABPOOL_DEMO_PASSWORD`를 설정했다면 `admin`, `instructor`, `student1`로 역할별 화면을 확인할 수 있다. 담당자가 현재 시간을 포함하는 실습을 요청하고 관리자가 승인한다. 담당자가 학생을 배정하면 학생 계정에서 수락·반납을 실행한다. 최고관리자는 **실습 관리 → 배정 보기**에서 개별 학생 배정을 취소하거나 실습 전체를 취소할 수 있다. 운영용 풀 한도는 대상 스토리지와 노드의 배정 가능량을 확인한 뒤 설정한다. 시연 초기 데이터는 `LABPOOL_POOL_VCPU`, `LABPOOL_POOL_RAM_MIB`, `LABPOOL_POOL_DISK_GIB`를 읽는다.

## 검증

PostgreSQL 통합 검증은 로컬 테스트용 PostgreSQL `127.0.0.1:55432/postgres`와 `labpool` 계정을 사용한다. `LABPOOL_IT_PASSWORD`를 그 계정의 비밀번호로 환경에 설정한 뒤 `mvn -B verify`를 실행한다. 테스트는 매번 새로운 `labpool_it_*` 스키마를 만든다. 이 환경변수가 빠지면 DB 통합 테스트는 건너뛴다.

검증 항목에는 실제 HTTP 로그인과 역할 제한, 승인·배정·수락·반납, 동시 승인, 동시 배정, 인접 예약 구간, 중간 롤백, 입력 검증, 회수 실패 후 자원 유지, PEM 접근 권한, 만료 시 회수가 포함된다.

2026년 12월 12일 로컬 PostgreSQL 16.16 통합 테스트 15개와 Proxmox 작업 처리기 테스트 12개를 통과했다. 통합 테스트에는 독립 서버 간 같은 VMID 사용, 같은 클러스터 내 중복 예약 방지, 다른 서버의 VM 작업 결과 차단, 명단 CSV와 기관 계정 매핑, 회수 후 VMID 재사용, 관리자 재처리와 취소가 포함된다.

학교 서버에 Java 21과 JAR을 배치하고 사용자 전용 임시 PostgreSQL로 실제 Proxmox 연동을 검증했다. Proxmox VE 9.3.1의 템플릿 `11999`에서 두 학생에게 각각 **2 vCPU · 2048 MiB RAM · 10 GiB 디스크**를 배정했다. 학생별 PEM으로 자기 VM에 접속했고, 다른 학생의 PEM 다운로드와 VM 접속은 차단됐다. 게스트의 인터넷 HTTPS 통신은 성공했고, 다른 VM, 호스트 관리 포트, EC2 메타데이터 주소로의 연결은 차단됐다. 웹 반납 후 두 VM이 삭제됐고 자원 복구, PEM 재다운로드 차단과 SSH 게이트웨이 키 폐기를 확인했다.

V3 검증에서는 학교 서버의 임시 DB에 반납 이력을 유지한 상태로 마이그레이션했다. 배정 `101`의 VM `12000`을 삭제하고 배정 `102`에 같은 번호를 사용했다. 두 학생은 각자 생성된 VM에 접속했고, 첫 학생의 키는 두 번째 VM이 사용 가능해진 뒤에도 거부됐다.

150 GiB 볼륨으로 할당 저장소를 전환한 뒤 배정 `103`의 부팅 디스크와 Cloud-Init 디스크가 모두 `labpool-vm-data`에 생성되는 것을 확인했다. 새 탄력적 IP 경유 학생 SSH, 10 GiB 게스트 디스크, 반납 시 두 논리 볼륨 제거, 자원 복구와 기존 논리 볼륨의 식별자 유지를 확인했다.

배정 `104`의 생성과 회수 결과가 앱에 기록되지 않은 상황을 시험했다. 관리자가 재처리를 요청하자 실행 중인 VM을 이어서 사용했고, 회수 때는 VM과 디스크가 이미 삭제됐음을 확인한 뒤 배정량을 돌려줬다.

배정 `105`가 실제 VM을 생성하는 중에 최고관리자가 실습을 취소했다. 생성 결과가 확인되자 VM을 회수했고, 디스크와 SSH 키가 제거된 뒤 실습이 취소 완료 상태가 되고 배정 용량이 복구되는 것을 확인했다.

서버 등록 기능 추가 후 기존 임시 DB를 V7로 올렸다. EC2 작업 처리기가 기본 서버의 스토리지 여유, 빈 VMID와 템플릿을 보고했다. 배정 `106`으로 실제 생성·학생 SSH 접속·반납을 확인했다. 반납 뒤 VM과 할당 스토리지의 디스크가 제거되고, PEM 다운로드가 차단됐으며 실습 용량이 복구됐다. 임시 DB의 백업을 별도 데이터베이스로 복원했고 Docker Compose 기본·기관 로그인 설정을 검사했다.

학교 제공 PostgreSQL 16.14의 동작 포트는 `127.0.0.1:5433`으로 확인했다. 배정받은 DB에서 V1–V7을 적용하고, 학교 DB에 저장한 실습 요청으로 EC2 VM 생성·학생 SSH 접속·반납을 검증했다. 승인된 학생만 PEM을 내려받았고, 회수 이후 VM과 할당 디스크가 삭제되며 자원과 키가 회수됐다. 운영용 `labpool` 스키마와 앱은 학교 계정에 배포했다. 앱에는 학교 서버의 루프백 포트 60000에서 SSH 터널로 접속한다. [학교 서버 배포 정보](docs/install.md#학교-실습-서버-배포)

## Proxmox 연동

학교 서버에서 LabPool 앱과 PostgreSQL을 실행하고, Debian 13 기반의 `m8i.2xlarge` EC2에서 Proxmox와 Python 작업 처리기를 실행하는 구성을 기준으로 한다. 먼저 EC2의 SSH와 KVM, Proxmox 노드·리소스 풀·Cloud-Init 템플릿·데이터스토어, 실습 VM의 네트워크를 확인한다. [중첩 가상화](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/amazon-ec2-nested-virtualization.html) · [Proxmox Cloud-Init](https://github.com/proxmox/pve-docs/blob/master/qm-cloud-init.adoc)

웹앱에 `LABPOOL_PROVIDER=proxmox`와 Base64로 인코딩한 무작위 32바이트 `LABPOOL_KEY_SECRET`을 설정한다. 작업 처리기 토큰은 최고관리자 화면에서 서버별로 발급한다. 기존의 `LABPOOL_WORKER_TOKEN` 환경변수는 아직 개별 토큰을 발급하지 않은 기본 서버에만 적용된다. 학생의 개인키는 재다운로드가 가능하도록 DB에 암호화해 보관하고, 본인의 사용 가능 상태에서만 제공한다. 해당 배정의 회수가 확인되면 DB의 키를 제거한다. 배포 환경에서는 사용자 로그인을 HTTPS로 제공한다.

| EC2 작업 처리기 환경변수 | 값 |
| --- | --- |
| `PVE_URL`, `PVE_CA_FILE` | Proxmox HTTPS 관리 주소와 필요한 경우 신뢰할 CA 파일 |
| `PVE_TOKEN_FILE` | `user@realm!token=secret` 값을 담은 권한이 제한된 파일 경로 |
| `PVE_NODE`, `PVE_POOL`, `PVE_STORAGE`, `PVE_TEMPLATE_VMID` | 대상 노드, 리소스 풀, 데이터스토어, Cloud-Init 템플릿 |
| `PVE_VMID_RANGE`, `PVE_VM_NAMESPACE` | LabPool 전용 VMID 범위와 배포 이름 |
| `PVE_GUEST_NETWORK`, `PVE_FIRST_GUEST_IP`, `PVE_GUEST_GATEWAY` | VM에 할당할 전용 대역, 첫 주소, 게이트웨이 |
| `PVE_GUEST_BRIDGE`, `PVE_GUEST_DNS` | 선택한 브리지와 VM DNS. 브리지를 지정하면 VMID에 대응하는 MAC을 부여한다. |
| `PVE_STUDENT_USER`, `PVE_TEMPLATE_DISK` | 기본값 `student`, `scsi0` |
| `LABPOOL_APP_URL`, `LABPOOL_WORKER_TOKEN_FILE` | 학교 앱의 HTTPS 주소 또는 SSH 터널의 루프백 주소, 토큰 파일 경로 |
| `LABPOOL_SERVER_CODE`, `LABPOOL_APP_CA_FILE` | 등록된 서버 코드와 앱 HTTPS 연결에 필요한 경우 신뢰할 CA 파일 |
| `PVE_STUDENT_JUMP_HOST`, `PVE_STUDENT_JUMP_PORT`, `PVE_STUDENT_JUMP_USER`, `PVE_STUDENT_JUMP_KEYS` | 학생 SSH 게이트웨이 주소, 포트(기본값 22), 사용자(기본값 `labpool-jump`), 배정별 공개키를 등록하는 디렉터리 |
| `PVE_STUDENT_SSH_HOST`, `PVE_STUDENT_SSH_PORT_BASE` | 이미 구성된 포트 포워딩으로 시연할 때 사용하는 호스트와 첫 포트. 두 값을 생략하면 학생에게 게스트 주소와 포트 22를 표시한다. |

```text
python3 scripts/proxmox_worker.py --check
python3 scripts/proxmox_worker.py --preflight
python3 scripts/proxmox_worker.py --once
```

`--check`는 템플릿 조회만 실행한다. 전용 테스트 VM 하나로 먼저 사양·학생 SSH·회수를 시험한다. 작업 응답이 끊기면 관리자 화면의 **확인이 필요한 VM 작업**에 원인과 VMID가 표시된다. **상태 확인 후 재처리**를 누르면 작업 처리기가 예약된 VMID의 실제 상태를 확인한다. 정상 생성된 VM은 이어서 사용한다. 해당 번호의 VM과 디스크가 모두 없으면 생성 작업을 다시 시작하거나 이미 삭제된 VM의 회수 처리를 마친다. 소유권이 다르거나 잔여 디스크가 있으면 검토 상태를 유지한다. 이 기능을 배포할 때는 V4 스키마를 포함한 앱과 작업 처리기를 한 버전으로 갱신한다.

### EC2 네트워크

- `labpool-guest-network.service`는 사설 브리지 `vmbr0`에 게스트 송신 NAT와 방화벽을 적용한다. [현재 규칙](scripts/proxmox_guest_network.nft)은 VM 인터페이스별 IP와 MAC을 고정한다. 실습 VM은 150 GiB EBS의 기존 LVM Thin Pool `vm-data`를 등록한 `labpool-vm-data` 스토리지와 VMID `12000–12009`를 사용한다. 30 GiB 루트 볼륨의 `labpool-vm`에는 원본 Cloud-Init 템플릿 `11999`가 있다. 배정 식별자는 DB에 따로 기록된다. 작업 처리기가 사용할 수 있는 번호를 보고하면 앱이 생성 전에 하나를 예약한다. 삭제 확인 후에 번호가 반환되며, 결과가 불확실한 작업은 검토 상태에서 예약을 유지한다. 범위나 게스트 대역을 바꿀 때는 작업 처리기와 방화벽의 주소 표를 함께 변경한다.
- Proxmox 관리 API는 작업 처리기가 EC2 내부에서 TLS로 호출한다. `labpool-school-relay.socket`은 EC2 루프백 `18081`에서 학교 서버의 루프백 `60000`으로 연결한다. 이 SSH 키는 학교 앱의 해당 포트만 연결할 수 있다. `labpool-worker.service`는 이 경로를 통해 작업을 받고 결과를 보낸다.
- 학생은 LabPool에서 받은 PEM을 사용해 EC2 포트 22의 `labpool-jump`를 거쳐 접속한다. [SSH 연결 프로그램](scripts/labpool-student-ssh)은 공개키가 해당 배정에 등록돼 있을 때만 VM의 SSH로 연결한다. 반납 시 키를 폐기하며 SSH 호스트 키는 배정별 이름으로 구분한다. 현재 검증된 출발지는 설정된 테스트 PC의 공인 IP다. 실제 수강생에게 개방할 때는 AWS 보안 그룹과 Proxmox 호스트 방화벽에 접속 출발지를 반영한다. EC2 공인 IP가 바뀌면 게이트웨이 주소와 기존 배정의 접속 안내를 갱신한다.

VMID 재사용 버전으로 업그레이드할 때는 기존 학생 VM과 게이트웨이 세션을 먼저 회수한다. 웹앱의 V3 마이그레이션은 확인된 반납 이력을 유지하면서 번호를 반환한다. 앱과 작업 처리기를 함께 갱신하고, 게이트웨이에서는 두 SSH 스크립트를 root 소유로 `/usr/local/libexec/`에 설치한다. `labpool-jump`는 유효한 셸과 스크립트의 공개키 공급 명령을 사용하고 `DisableForwarding yes`를 적용한다. 인증된 키에 등록된 명령으로만 학생 SSH 연결을 처리한다.
