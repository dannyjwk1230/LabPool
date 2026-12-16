# 물리 서버 및 클라우드 배포

LabPool 앱과 PostgreSQL에는 Linux와 Docker Compose 또는 Java 21이 필요하다. VM을 실행하는 각 서버에는 Proxmox VE, KVM, Cloud-Init 템플릿, 데이터스토어, 게스트 네트워크, VMID 할당 구간이 필요하다. 현재 구성에서 EC2가 Proxmox 호스트이고 학교 서버의 웹앱과 DB는 실습·배정·작업 이력 및 인증 정보를 보관한다. VM 디스크는 EC2의 150 GiB EBS 볼륨의 `labpool-vm-data`에 생성한다.

## 앱과 DB

소스 디렉터리의 Linux 셸에서 실행한다.

```bash
bash scripts/labpool-init-secrets.sh
docker compose config -q
docker compose up -d --build
curl --fail --silent http://127.0.0.1:8080/login -o /dev/null
```

호스트 포트는 `LABPOOL_HTTP_PORT`로 설정한다. 기본 구성은 앱 포트를 호스트 루프백에 바인딩한다. 사용자·원격 작업 처리기를 연결할 때는 신뢰된 HTTPS 리버스 프록시 또는 운영 터널을 구성한다. 프록시에서 외부의 전달 헤더를 지우고 신뢰할 수 있는 값으로 설정한다. 첫 최고관리자의 아이디는 `LABPOOL_ADMIN_USERNAME`이고 초기 비밀번호는 `secrets/admin-password`에 있다. `secrets/`는 호스트에서 디렉터리 권한을 0700으로 유지한다. 안의 파일은 Compose가 비특권 컨테이너에 마운트할 수 있도록 읽기 전용으로 생성된다.

외부 제공 PostgreSQL을 사용하면 앱의 JDBC 설정에 DB 주소·이름·계정·스키마를 지정하고 `LABPOOL_DB_PASSWORD`와 `LABPOOL_KEY_SECRET`을 서비스의 비밀 설정으로 주입한다. 앱은 Flyway 마이그레이션을 자동으로 실행한다. 학교 실습 서버에서 운영할 때는 안내된 웹 포트 60000–60999 중 배정된 포트와 승인된 경로를 사용한다. 기존 배포에서 업그레이드할 때는 DB와 기존 키 암호화 비밀을 먼저 백업하고, 생성·회수가 끝난 상태에서 앱을 갱신한 뒤 작업 처리기를 갱신한다.

### 학교 실습 서버 배포

학교 계정의 배정 DB는 학교 서버 내부의 `127.0.0.1:5433`에서 연결한다. DB 이름과 DB 사용자는 배정받은 학교 서버 아이디이고, LabPool의 운영 스키마는 `labpool`이다. 앱은 `127.0.0.1:60000`에서 실행하며 EC2 작업 처리기는 기존 SSH 릴레이를 통해 앱에 연결한다.

학교 계정의 `~/labpool/bin/labpool`에서 `status`, `start`, `stop`으로 프로세스를 관리한다. 실행 파일은 `~/labpool/releases/`, 시작 로그는 `~/labpool/run/`, DB 인증 정보와 초기 관리자 비밀번호는 계정 전용 `~/labpool/secrets/`에 있다. 최초 관리자 아이디는 `admin`이다.

## Proxmox 작업 처리기

1. 최고관리자 대시보드에서 서버 코드·이름·용량 한도를 등록한다. 같은 Proxmox 클러스터의 노드를 여러 개 등록하면 **공유 VMID 범위**에 같은 값을 입력한다.
2. 등록 직후 화면에 나온 토큰을 해당 서버의 토큰 파일에 저장한다. Proxmox 전용 API 토큰은 별도 파일에 보관한다. 두 파일은 작업 처리기 사용자만 읽을 수 있도록 제한한다.
3. [작업 처리기 설정 예시](../scripts/worker.env.example)를 기반으로 앱 주소·CA, 서버 코드, Proxmox API와 노드, 리소스 풀·데이터스토어, 템플릿과 VMID 구간을 지정한다. 여러 템플릿을 제공할 때는 `PVE_TEMPLATE_VMIDS`에 콤마로 구분해 추가한다. 같은 호스트에서 작업 처리기가 여러 개라면 각 VMID·게스트 주소·브리지·게이트웨이 키 등록 경로가 충돌하지 않도록 구성한다.
4. 작업 처리기와 설정을 설치하고, 실행 사용자 환경에서 `python3 -B /opt/labpool/proxmox_worker.py --preflight`를 실행한다. [systemd 서비스 예시](../scripts/labpool-worker.service.example)를 환경에 맞게 설치한 뒤 서비스를 시작한다. 대시보드에서 서버 상태와 템플릿을 확인한다.
5. 배포한 서버에서 작은 테스트 실습을 생성한다. 학생 수락 → VM 생성 → SSH 접속 → 반납과 PEM 폐기까지 확인한다.

링크드 클론을 제공할 템플릿은 먼저 지정한 `PVE_STORAGE`로 복사하고, 부팅 디스크와 Cloud-Init 디스크를 같은 스토리지에 둔 채 읽기 전용 템플릿으로 전환한다. 이 스토리지는 링크드 클론을 지원해야 한다. 템플릿 번호를 `PVE_TEMPLATE_VMIDS`와 `PVE_LINKED_TEMPLATE_VMIDS`에 추가하고 작업 처리기를 재시작한 뒤, 실습 요청에서 그 템플릿을 선택한다. 해당 템플릿에서 생성한 VM이 남아 있으면 기존 베이스 디스크를 보존하고, 새 이미지는 별도 VMID로 등록한다.

학교 앱과 작업 처리기를 같이 갱신하면 서버별로 링크드 클론 생성 작업을 최대 4개까지 동시에 실행한다. 나머지 작업은 접수 순서대로 대기하며, 전체 복제·전원 제어·회수는 한 번에 한 건씩 실행한다. 병렬로 진행하던 생성이 실패하면 해당 배정과 VMID를 확인 필요 상태에 보존하고, 다른 생성 작업과 대기열 처리를 이어간다.

VM 사용자는 게스트의 SSH 또는 배정별 키를 검사하는 점프 호스트로 접속한다. 점프 호스트를 쓰는 경우 [SSH 구성과 현재 게스트 네트워크](../README.md#ec2-네트워크)를 함께 적용한다. 작업 처리기의 `ReadWritePaths`와 게이트웨이 공개키 디렉터리 권한은 서비스 사용자에게 필요한 범위로 지정한다. 물리 장비의 VLAN·브리지·방화벽과 게이트웨이 구성은 각 배포에 맞춰 준비한다.

## 선택 사항인 기관 로그인

기관의 HTTPS OIDC 발급자에서 confidential client를 등록한다. Redirect URI는 외부 HTTPS 주소의 `/login/oauth2/code/campus`다. `LABPOOL_OIDC_ISSUER`와 `LABPOOL_OIDC_CLIENT_ID`를 설정하고, 클라이언트 비밀을 `secrets/oidc-client-secret`에 저장한다. 기존 비밀과 동일하게 디렉터리 접근과 파일의 컨테이너 읽기 권한을 적용한다.

```bash
docker compose -f compose.yaml -f compose.oidc.yaml config -q
docker compose -f compose.yaml -f compose.oidc.yaml up -d --build
```

최고관리자가 대시보드에서 등록된 학생·실습담당자 계정과 기관의 `sub` 값을 연결한다. 먼저 테스트 계정으로 기관 로그인과 해당 역할의 화면 진입을 확인한다. 최고관리자 접근에는 로컬 로그인을 사용한다.

## 백업과 복원 확인

```bash
bash scripts/labpool-db-backup.sh /srv/labpool-backups/labpool-20261212.dump
bash scripts/labpool-db-restore.sh /srv/labpool-backups/labpool-20261212.dump labpool_restore_20261212
```

백업 디렉터리는 미리 만들고 접근을 제한한다. 백업 스크립트는 신규 파일에만 저장한다. 복원 스크립트는 아카이브를 검사하고 새 데이터베이스를 만든 뒤 단일 트랜잭션으로 복원한다. 대상 데이터베이스가 이미 있으면 중단한다. 복원 도중 오류가 나면 원본 DB는 계속 사용할 수 있고, 다음 확인은 새 복원 대상 이름으로 실행한다. 복원본을 서비스에 연결하기 전 마이그레이션 이력과 계정·수업·배정을 조회한다.

PostgreSQL 백업과 함께 기존 `LABPOOL_KEY_SECRET`의 안전한 사본을 보존한다. 이 비밀은 DB에 암호화된 활성 학생 키를 복호화하는 데 필요하다. Proxmox 템플릿과 VM 디스크의 백업은 Proxmox 쪽에서 관리한다. 장애 뒤 과거 DB로 돌아갈 때는 작업 처리기를 연결하기 전에 활성 배정과 실제 VM·디스크·게이트웨이 키를 대조한다. [예외 대응과 역할별 화면](operations.md)
