# DSMon — Container-based Distributed Monitoring & Failure Detection

분산처리 과제 2. Docker 위의 기존 마이크로서비스(Weaveworks **Sock Shop**, 14개 컨테이너)를
**소스코드 수정 없이** 바깥에서 관찰하는 모니터링·장애 탐지 프레임워크입니다.
수집, 저장, 탐지, UI, 실험 도구를 모두 **Java 21**로 직접 구현했습니다. 대시보드는 바닐라 JS(canvas/SVG)입니다.
Prometheus, Grafana, 차트 라이브러리는 쓰지 않았습니다.

![architecture](report/figures/architecture.png)

**보고서**: [report/REPORT.pdf](report/REPORT.pdf) · [report/REPORT.docx](report/REPORT.docx) (원본 [report/REPORT.md](report/REPORT.md))

## 제출물 안내

| 과제 제출물 | 위치 |
|---|---|
| 전체 소스코드 | `monitor/` (에이전트, 수집 서버·탐지 엔진, 대시보드, 실험 도구, 부하 생성기), `deploy/multi-vm/` |
| Docker Compose 배포 파일 | `target-app/docker-compose.yml`, `monitor/docker-compose.yml`, `monitor/docker-compose.loadgen.yml`, `deploy/multi-vm/*.yml` |
| README | 이 문서 |
| 시스템 아키텍처, 수집·탐지 알고리즘 설명 | 보고서 §2–§5 |
| 기본 대시보드 시연 화면 | 보고서 §6, §8 · `report/screenshots/` (정상 화면, 장애별 화면, VM 노드 장애 화면) |
| 장애 실험 및 결과 분석 보고서 | 보고서 §8–§11 · 원본 데이터 `results/` |
| 보너스 구현 증빙 (L1–L3) | 보고서 §7 · `report/screenshots/map_*`, `discovery_*`, `E4_block_fault_map_*`, `results/discovery_latency.txt` |

## 대시보드

![dashboard](report/screenshots/overview_normal.png)
*1920×1080 한 화면: 왼쪽은 전체 상태·현재 장애·노드·서비스 14개, 오른쪽은 지표 추이 4종과 최근 장애·복구 기록*

![service map](report/screenshots/E4_block_fault_map_full.png)
*서비스 지도(보너스): 실제 트래픽으로 찾은 호출 관계. E4 실험 중 orders → shipping 구간만 실패로 표시됨*

## 결과 요약

장애 주입 실험 34회(자동 측정). 노드 장애(E5a·E5b)는 **GCP VM 3대(노드 1개 = VM 1대)**에서 실제 VM 크래시와 네트워크 격리로 수행했습니다.

| 실험 (반복) | 환경 | 탐지 | 탐지 지연 평균 | 복구 인지 | 장애 중 독립 오탐 |
|---|---|---|---|---|---|
| E1 CPU 과부하 (5) | 단일 호스트 | 5/5 | 8.6 s | 8.0 s | 0 |
| E2a 컨테이너 중지 (4) | 단일 호스트 | 4/4 | 1.5 s | 5.7 s | 0 |
| E2b 프로세스 hang, SIGSTOP (4) | 단일 호스트 | 4/4 | 7.7 s | 7.7 s | 1 |
| E3 netem 지연 300 ms (5) | 단일 호스트 | 5/5 | 9.0 s | 22.6 s | 0 |
| E4 서비스 간 차단 (4) | 단일 호스트 | 4/4 | 9.6 s | 12.3 s | 0 |
| E5c agent만 장애 (3) | 단일 호스트 | 3/3 | 3.9 s | 5.9 s | 0 (서비스 상태 변화 0) |
| E5a VM 크래시, 커널 리셋 (3) | GCP VM 3대 | 3/3 | 4.4 s | 11.0 s | 0 |
| E5b VM 네트워크 격리 (3) | GCP VM 3대 | 3/3 | 3.7 s | 10.5 s | 0 |
| E5c agent만 장애 (3) | GCP VM 3대 | 3/3 | 4.0 s | 6.6 s | 0 (서비스 상태 변화 0) |

- 측정 정확도: probe는 주입한 지연(0–800 ms) + 0.8 ms 이내, TCP SYN RTT는 + 0.15 ms 이내
- Agent 오버헤드: 컨테이너 7개에서 CPU 1.5 %·메모리 80 MiB, 47개에서 CPU 9.6 %·메모리 156 MiB
- Collector: 1 core로 report 786건/s, 이벤트 약 17.5만 개/s, 오류 0건
- 정상 상태 오탐(soak 20분): 조용한 구간 root 1건, probe 실패 1/25,200
- 동적 발견: 설정에 없는 새 서비스와 그 edge를 3.5 s 만에 지도에 표시

## 구성

| 경로 | 내용 |
|---|---|
| `target-app/docker-compose.yml` | 모니터링 대상인 Sock Shop 14개 서비스. upstream 이미지를 그대로 쓰고, 노드 라벨(`sim.node`)과 리소스 limit만 추가 |
| `monitor/agent/` | **Node Agent** (순수 Java 21): cgroup v2/procfs 리소스, Docker Engine API(unix socket), 컨테이너 netns 패킷 관찰(`nsenter` + `tcpdump` pcap 스트림을 Java로 파싱), 연결 테이블, Active Probe, Heartbeat |
| `monitor/collector/` | **Collector + Detection Engine** (Java 21 + Spring Boot, SQLite): 수신·정규화·hot/warm 저장·조회 API, 탐지 엔진 |
| `monitor/dashboard/` | **One-Screen Dashboard + Service Map** (바닐라 JS, 직접 구현한 차트). collector가 서빙 |
| `monitor/tools/` | **실험 도구** (Java 21): 장애 주입기, 실험 실행기 E1–E5, 벤치마크 B1–B5, 다중 VM 실행기, 스크린샷, 그래프, 보고서 PDF 생성 |
| `monitor/loadgen/` | 외부 사용자 트래픽 생성기 (Java 21). 사용자가 체감하는 p95와 에러를 `results/loadgen.csv`에 기록 |
| `monitor/chaos-helper/` | 장애 주입 헬퍼 이미지(alpine + iproute2/iptables/nsenter). 대상 컨테이너 바깥에서 cgroup·netns에 들어감 |
| `monitor/docker-compose.yml` | collector 1개 + 노드별 agent 3개 |
| `deploy/multi-vm/` | VM 3대 배포(Swarm overlay)와 노드 장애 주입 스크립트. [README](deploy/multi-vm/README.md) |
| `report/` | 보고서(아키텍처, 알고리즘, 실험·성능 분석, 한계), 그림, 대시보드 스크린샷 |
| `results/` | 실험·벤치마크 원본 JSON |

## 실행 방법 (Docker Desktop / Linux Docker, cgroup v2)

빌드는 모두 Docker 멀티스테이지(Maven → JRE)라서 로컬에 JDK나 Maven이 없어도 됩니다.

```bash
docker compose -f target-app/docker-compose.yml up -d              # 1) 대상 앱 (네트워크 sockshop 생성)
docker compose -f monitor/docker-compose.yml up -d --build         # 2) collector + agent x3
docker compose -f monitor/docker-compose.loadgen.yml up -d --build # 3) 사용자 트래픽
docker build -t dsmon/chaos:latest monitor/chaos-helper            # 4) 장애 주입 헬퍼
docker build -t dsmon/tools:latest monitor/tools                   # 5) 실험 도구
```

- 대시보드: <http://localhost:8080/> (Overview / Service Map 탭)
- 쇼핑몰: <http://localhost:8079/>
- API 예시: `/api/v1/overview`, `/api/v1/incidents?active=1`, `/api/v1/topology?minutes=5`,
  `/api/v1/series?metric=p95_ms&scope=svc`, `/api/v1/history?table=probe&key=payment`, `/api/v1/stats`
- collector는 기동 후 45 s 동안 지연 baseline을 학습합니다(warm-up). 실험은 기동 후 1–2분 뒤에 시작합니다.

### 실험 도구 실행

도구는 컨테이너로 실행합니다. Windows는 `monitor/tools/dsmon.ps1`, Linux/macOS는 `monitor/tools/dsmon.sh`를 씁니다.

```bash
sh monitor/tools/dsmon.sh chaos cpu catalogue 60 2       # E1  CPU 과부하
sh monitor/tools/dsmon.sh chaos stop payment             # E2a 컨테이너 중지   (chaos start payment)
sh monitor/tools/dsmon.sh chaos hang payment             # E2b 프로세스 정지   (chaos resume payment)
sh monitor/tools/dsmon.sh chaos delay catalogue 300      # E3  300 ms 지연     (chaos undelay catalogue)
sh monitor/tools/dsmon.sh chaos block orders shipping    # E4  연결 차단       (chaos unblock orders shipping)
sh monitor/tools/dsmon.sh chaos agent-stop node-3        # E5c agent만 장애    (chaos agent-start node-3)

sh monitor/tools/dsmon.sh experiments E1_cpu:5 E2a_stop:4 E2b_hang:4 E3_delay:5 E4_block:4 E5c_agent_stop:3
sh monitor/tools/dsmon.sh bench accuracy overhead ingest interval soak
sh monitor/tools/dsmon.sh screenshots normal discovery e4map
sh monitor/tools/dsmon.sh figures
sh monitor/tools/dsmon.sh report
```

노드 크래시·격리(E5a, E5b)는 VM 3대에서 `dsmon-tools multivm`으로 실행합니다. 절차는 [deploy/multi-vm/README.md](deploy/multi-vm/README.md)를 봅니다.

참고: load generator는 테스트 고객 한 명으로 계속 주문합니다. 주문 이력이 수천 건 쌓이면 orders(JVM)가 이력 처리로 과부하에 빠지므로,
긴 실험 전에는 주문 데이터를 비웁니다: `docker exec sockshop-orders-db-1 mongo --quiet data --eval 'db.customerOrder.remove({})'` (보고서 §8.3, §10 #15).

## 주요 설정 (환경 변수)

| 이름 | 기본값 | 의미 |
|---|---|---|
| `REPORT_INTERVAL` / `PROBE_INTERVAL` / `HEARTBEAT_INTERVAL` | 2 / 2 / 1 s | agent 수집·probe·heartbeat 주기 |
| `HB_SUSPECT_S` / `HB_UNREACH_S` | 3.5 / 8 s | heartbeat 미수신 시 SUSPECTED / UNREACHABLE로 판정하는 기준 |
| `PROBE_K`, `PROBE_FAIL_M` | 3, 2 | vantage(관측 노드)마다 최근 K개 probe 중 M개 이상 실패하면 fail. 노드 과반이 fail이면 DOWN |
| `LAT_WARN_MS`, `BASELINE_FACTOR` | 250, 3 | 지연 임계값 = max(250 ms, 3 × 정상 p95 상단 포락선(비대칭 EWMA)) |
| `LAT_WINDOW_S`, `LAT_MIN_SAMPLES` | 20 s, 10 | 지연 판정 창 / 최소 표본 수 |
| `ERR_WARN` / `ERR_CRIT` | 0.10 / 0.50 | 에러율 경고 / 심각 |
| `CPU_WARN`, `MEM_WARN` | 85 %, 90 % | limit 대비 사용률 |
| `WINDOW_S`, `EXIT_TICKS`, `FLAP_WINDOW_S` | 10 s, 5, 60 s | 통신 품질 집계 창 / 복구로 판정하는 연속 정상 tick 수 / flap 판정 창 |
| `RETENTION_S` | 6 h | warm tier(SQLite) 보존 기간 |
