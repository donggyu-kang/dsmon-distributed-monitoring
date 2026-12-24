# DSMon

**애플리케이션 코드를 고치지 않고 컨테이너 밖에서 관찰하는 분산 모니터링 및 장애 탐지 시스템**

DSMon은 Docker에서 실행 중인 마이크로서비스의 자원, 상태, 서비스 간 통신을 관찰해 장애를 찾고, 어디가 원인이고 어디가 그 영향인지 구분해 보여 줍니다. 공개 데모 쇼핑몰인 [Sock Shop](https://github.com/microservices-demo/microservices-demo)(서비스 14개)을 원본 이미지 그대로 띄워 검증했습니다.

수집, 저장, 탐지, 대시보드를 Prometheus나 Grafana 없이 직접 구현했습니다.

- 장애 주입 실험 **34회를 모두 탐지**, 장애와 무관한 오탐은 1건
- 노드 장애는 **GCP VM 3대**에서 실제로 VM을 멈추고 네트워크를 끊어 검증
- 설정에 없는 새 서비스를 **3.5초 만에** 발견해 서비스 지도에 표시

[보고서 (PDF)](report/REPORT.pdf) · [시연 영상 (3분 17초)](report/video/시연영상.mp4)

## 대시보드

payment 서비스를 멈춘 실험(E2b) 중의 화면입니다. 원인인 payment와, 그 영향으로 실패한 호출을 나누어 보여 줍니다.

![장애 중 대시보드](report/screenshots/E2b_hang_fault_overview.png)

서비스 지도는 미리 적어 둔 목록이 아니라 실제 트래픽으로 그립니다. 아래는 orders와 shipping 사이의 통신을 막은 실험(E4)입니다. 막힌 구간(orders → shipping)과 그 영향을 받은 구간(front-end → orders)이 빨간 점선으로 표시되고, shipping 서비스 자체는 정상으로 남아 있습니다.

![서비스 지도](report/screenshots/E4_block_fault_map_full.png)

## 시스템 구성

![시스템 구성](report/figures/architecture.png)

| 구성 요소 | 역할 | 기술 |
|---|---|---|
| Node Agent | 노드마다 하나씩 실행되어 자원, 패킷, 서비스 응답을 관찰하고 보고 | Java 21 (프레임워크 없음), cgroup v2, `tcpdump` |
| Collector | 보고를 서비스 단위로 정리해 저장하고 조회 API 제공 | Java 21, Spring Boot, SQLite |
| Detection Engine | 1초마다 규칙을 평가해 장애를 열고 닫음 (Collector 안에서 실행) | Java 21 |
| Dashboard | 전체 현황과 서비스 지도 | HTML, JavaScript (차트 직접 구현) |

## 핵심 설계

### 1. 코드 수정 없이 서비스 간 호출 관찰

에이전트가 각 컨테이너의 네트워크 네임스페이스에서 패킷을 받아 HTTP 요청과 응답을 직접 짝지어 해석합니다. 이렇게 응답 시간, 오류, 연결 실패를 측정하고 호출 관계도 찾습니다. 대상 컨테이너 안에는 아무것도 설치하지 않습니다.

### 2. 여러 노드에서 점검하고 과반으로 판정

세 에이전트가 모든 서비스를 2초마다 점검합니다. 한 노드에서 최근 3회 중 2회 이상 실패하면 그 노드는 실패로 보고, 과반의 노드가 실패일 때만 서비스를 `DOWN`으로 판정합니다. 일부 노드에서만 실패하면 경로 문제를 의심해 `SUSPECTED`로 표시합니다.

포트가 열렸는지만 보지 않고 실제 응답까지 확인하므로, 프로세스가 살아 있지만 멈춘 상태도 찾아냅니다.

### 3. 에이전트 고장과 노드 고장을 구분

생존 신호(heartbeat)가 끊겼다고 바로 서비스 장애로 보지 않고, 다른 노드의 점검 결과와 함께 판단합니다.

| 생존 신호 | 다른 노드에서 본 서비스 | 노드 상태 | 서비스 상태 |
|---|---|---|---|
| 끊김 | 응답함 | `UNREACHABLE` (에이전트 고장으로 추정) | 정상 유지 |
| 끊김 | 모두 응답 없음 | `DOWN` | `UNREACHABLE` |

노드가 꺼졌는지 네트워크만 끊겼는지는 밖에서 알 수 없습니다. 그래서 그 노드의 서비스를 `DOWN`으로 단정하지 않습니다.

### 4. 원인과 영향을 구분

서비스 하나가 멈추면 그 서비스를 호출하는 쪽에서도 오류가 납니다. 호출 관계를 따라 이런 오류를 원인 장애에 연결하고, 원인만 대표로 보여 줍니다. 원인이 먼저 복구되어도 남은 영향이 새로운 원인으로 바뀌지 않게 연결을 유지합니다.

### 5. 일시적인 흔들림을 걸러 냄

조건이 규칙별로 정한 횟수(1~4회)만큼 연속으로 맞을 때만 장애를 열고, 5회 연속 정상이면 닫습니다. 응답 시간은 고정값이 아니라 `max(250ms, 평소 값 × 3)`과 비교해, 원래 느린 서비스가 계속 경고를 내지 않게 했습니다.

## 실험 결과

장애를 자동으로 주입하고 탐지와 복구 시각을 기록했습니다.

| 실험 | 환경 | 탐지 | 평균 탐지 시간 | 평균 복구 인지 시간 | 오탐 |
|---|---|---:|---:|---:|---:|
| E1. CPU 과부하 | 단일 호스트 | 5/5 | 8.6초 | 8.0초 | 0 |
| E2a. 컨테이너 중지 | 단일 호스트 | 4/4 | 1.5초 | 5.7초 | 0 |
| E2b. 프로세스 멈춤 | 단일 호스트 | 4/4 | 7.7초 | 7.7초 | 1 |
| E3. 네트워크 지연 300ms | 단일 호스트 | 5/5 | 9.0초 | 22.6초 | 0 |
| E4. 서비스 간 통신 차단 | 단일 호스트 | 4/4 | 9.6초 | 12.3초 | 0 |
| E5c. 에이전트만 고장 | 단일 호스트 | 3/3 | 3.9초 | 5.9초 | 0 |
| E5a. 노드 고장 | GCP VM 3대 | 3/3 | 4.4초 | 11.0초 | 0 |
| E5b. 노드 네트워크 격리 | GCP VM 3대 | 3/3 | 3.7초 | 10.5초 | 0 |
| E5c. 에이전트만 고장 | GCP VM 3대 | 3/3 | 4.0초 | 6.6초 | 0 |

- 오탐은 주입한 장애와 연결되지 않은 경고입니다. 원인에 연결된 영향은 따로 셌습니다.
- E3의 복구 인지가 느린 것은 응답 시간을 최근 20초 기준으로 판정하기 때문입니다.
- E5c에서 에이전트가 멈춰도 서비스를 `DOWN`으로 잘못 판정한 경우는 없었습니다.

**첫 실험 결과는 제외했습니다.** 단일 호스트에서 처음 실행한 25회도 모두 탐지했지만 오탐이 18건 나왔습니다. 주로 대상 앱에서 실제로 일어난 다른 문제였습니다. 테스트 고객 한 명에게 주문이 9,921건 쌓여 orders가 과부하에 빠졌고, front-end도 재시작을 반복했습니다. 주문 데이터를 비우고 다시 측정했으며, 첫 결과는 [따로 보관](results/excluded_orders_gc_contaminated)했습니다.

### 성능

| 항목 | 결과 |
|---|---|
| 지연 측정 오차 | 0~800ms를 주입했을 때 서비스 점검은 0.8ms 이내, TCP 연결 시간은 0.15ms 이내 |
| 에이전트 부하 | 컨테이너 7개에서 CPU 1.5%(1코어 기준), 메모리 80MiB<br>컨테이너 47개에서 CPU 9.6%, 메모리 156MiB |
| Collector 처리량 (1코어) | 이벤트 100개짜리 보고 초당 786건<br>이벤트 2,000개짜리 보고 초당 88건 (이벤트 17.5만 개) |
| 장애가 없을 때의 오탐 | 평소 수준의 부하로 약 15분 동안 1건 |

실험별 분석은 [보고서](report/REPORT.md), 원본 데이터는 [`results/`](results)에 있습니다.

## 실행 방법

cgroup v2를 쓰는 Docker(Docker Desktop 또는 Linux)가 필요합니다. 빌드도 Docker 안에서 하므로 JDK나 Maven은 설치하지 않아도 됩니다.

> [!WARNING]
> 로컬 실험용입니다. 에이전트는 패킷을 관찰하기 위해 `privileged` 권한과 Docker 소켓을 사용하고, 대시보드와 API에는 로그인이 없습니다. 외부에 공개된 서버에서 그대로 실행하지 마세요.

```bash
# 1. 관찰 대상 쇼핑몰
docker compose -f target-app/docker-compose.yml up -d

# 2. Collector와 에이전트 3개
docker compose -f monitor/docker-compose.yml up -d --build

# 3. 사용자 트래픽
docker compose -f monitor/docker-compose.loadgen.yml up -d --build
```

- 대시보드: http://localhost:8080
- 쇼핑몰: http://localhost:8079

Collector는 시작 후 45초 동안 평소 응답 시간을 학습합니다. 장애 실험은 1~2분 뒤에 시작하세요.

부하 생성기는 Git이 추적하는 `results/loadgen.csv`에 기록을 계속 추가합니다.

### 장애 주입해 보기

```bash
docker build -t dsmon/chaos:latest monitor/chaos-helper
docker build -t dsmon/tools:latest monitor/tools

sh monitor/tools/dsmon.sh chaos hang payment      # payment 멈추기
sh monitor/tools/dsmon.sh chaos resume payment    # 되돌리기
```

Windows PowerShell에서는 `sh monitor/tools/dsmon.sh` 대신 `.\monitor\tools\dsmon.ps1`을 사용합니다.

<details>
<summary><b>다른 장애와 전체 실험 명령</b></summary>

| 장애 | 주입 | 되돌리기 |
|---|---|---|
| E1. CPU 과부하 (60초) | `chaos cpu catalogue 60 2` | 시간이 지나면 끝남 |
| E2a. 컨테이너 중지 | `chaos stop payment` | `chaos start payment` |
| E2b. 프로세스 멈춤 | `chaos hang payment` | `chaos resume payment` |
| E3. 지연 300ms | `chaos delay catalogue 300` | `chaos undelay catalogue` |
| E4. 통신 차단 | `chaos block orders shipping` | `chaos unblock orders shipping` |
| E5c. 에이전트 중지 | `chaos agent-stop node-3` | `chaos agent-start node-3` |

```bash
sh monitor/tools/dsmon.sh experiments E1_cpu:5 E2a_stop:4 E2b_hang:4 E3_delay:5 E4_block:4 E5c_agent_stop:3
sh monitor/tools/dsmon.sh bench accuracy overhead ingest interval soak
sh monitor/tools/dsmon.sh screenshots normal discovery e4map
sh monitor/tools/dsmon.sh figures
sh monitor/tools/dsmon.sh report
```

이 명령들은 `results/`와 `report/`의 기존 파일을 덮어쓸 수 있습니다.

주문이 수천 건 쌓이면 orders 서비스가 과부하에 빠지므로, 긴 실험 전에는 주문 데이터를 비웁니다.

```bash
docker exec sockshop-orders-db-1 mongo --quiet data --eval 'db.customerOrder.remove({})'
```

노드 고장과 격리(E5a, E5b)는 VM 3대가 필요합니다. 절차는 [다중 VM 배포 문서](deploy/multi-vm/README.md)에 있습니다.

</details>

### 종료

```bash
docker compose -f monitor/docker-compose.loadgen.yml down
docker compose -f monitor/docker-compose.yml down
docker compose -f target-app/docker-compose.yml down
```

수집한 데이터는 Docker 볼륨에 남습니다. 함께 지우려면 두 번째 명령에 `-v`를 붙입니다.

## 한계

- 암호화되지 않은 HTTP/1.x만 요청 단위로 해석합니다. HTTPS와 gRPC는 연결 수준까지만 볼 수 있습니다.
- Collector가 한 대라서 멈추면 장애 판정도 멈춥니다.
- 트래픽이 드문 호출 구간은 장애를 늦게 찾고, 호출이 없으면 찾지 못합니다.
- 서서히 느려지는 장애는 평소 값도 함께 올라가 놓칠 수 있습니다.
- E1~E4는 한 대의 호스트에서 측정해, 실제 서버 간 네트워크 지연은 반영되지 않았습니다.

## 프로젝트 구조

```text
.
├── target-app/          # 관찰 대상 (Sock Shop)
├── monitor/
│   ├── agent/           # 노드 에이전트
│   ├── collector/       # 수집 서버와 탐지 엔진
│   ├── dashboard/       # 대시보드와 서비스 지도
│   ├── loadgen/         # 사용자 트래픽 생성기
│   ├── chaos-helper/    # 장애 주입 보조 이미지
│   └── tools/           # 장애 주입, 실험, 성능 측정, 보고서 생성
├── deploy/multi-vm/     # VM 3대 배포와 노드 장애 실험
├── results/             # 실험과 성능 측정 원본 데이터
└── report/              # 보고서, 그림, 스크린샷, 시연 영상
```

<details>
<summary><b>주요 설정 (환경 변수)</b></summary>

| 이름 | 기본값 | 의미 |
|---|---|---|
| `REPORT_INTERVAL`, `PROBE_INTERVAL` | 2초 | 상태 보고 주기, 서비스 점검 주기 |
| `HEARTBEAT_INTERVAL` | 1초 | 생존 신호 주기 |
| `HB_SUSPECT_S`, `HB_UNREACH_S` | 3.5초, 8초 | 생존 신호가 끊긴 뒤 `SUSPECTED`, `UNREACHABLE`로 바꾸는 시간 |
| `PROBE_K`, `PROBE_FAIL_M` | 3, 2 | 노드별 최근 점검 K회 중 M회 이상 실패하면 실패로 판정 |
| `LAT_WARN_MS`, `BASELINE_FACTOR` | 250ms, 3 | 응답 시간 경고 기준의 최솟값, 평소 값에 곱하는 배수 |
| `LAT_WINDOW_S`, `LAT_MIN_SAMPLES` | 20초, 10 | 응답 시간을 판정하는 구간, 필요한 최소 요청 수 |
| `ERR_WARN`, `ERR_CRIT` | 0.10, 0.50 | 오류율 경고, 심각 기준 |
| `CPU_WARN`, `MEM_WARN` | 85%, 90% | 컨테이너 한도 대비 사용률 경고 기준 |
| `WINDOW_S` | 10초 | 오류율과 통신 실패를 집계하는 구간 |
| `EXIT_TICKS` | 5 | 복구로 판정하는 연속 정상 횟수 |
| `FLAP_WINDOW_S` | 60초 | 이 시간 안에 재발하면 기존 장애를 다시 엶 |
| `RETENTION_S` | 21600 (6시간) | SQLite 보존 기간 |

`REPORT_INTERVAL`과 `PROBE_INTERVAL`은 실행할 때 환경 변수로 바꿀 수 있습니다. 나머지는 `monitor/docker-compose.yml`의 `environment`에 추가합니다.

</details>

## 과제 정보

분산처리 과목의 과제로 만들었습니다. 만든 사람은 강동규([@donggyu-kang](https://github.com/donggyu-kang))입니다.

<details>
<summary><b>과제 제출물 위치</b></summary>

| 제출물 | 위치 |
|---|---|
| 소스코드 | `monitor/`, `deploy/multi-vm/` |
| Docker Compose 파일 | `target-app/`, `monitor/`, `deploy/multi-vm/` |
| 아키텍처, 수집·탐지 알고리즘 | 보고서 2~5장 |
| 대시보드 시연 화면 | 보고서 6장, 8장, `report/screenshots/` |
| 장애 실험과 결과 분석 | 보고서 8~11장, `results/` |
| 보너스: 서비스 지도 (L1~L3) | 보고서 7장, `results/discovery_latency.txt` |

보고서: [PDF](report/REPORT.pdf) · [DOCX](report/REPORT.docx) · [Markdown](report/REPORT.md)

</details>
