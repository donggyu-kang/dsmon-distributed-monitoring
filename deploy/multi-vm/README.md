# 다중 VM 배포와 노드 장애 실험 (E5)

과제 조건 "노드 장애 실험은 다중 호스트/VM 환경에서 수행"을 맞추기 위한 배포 키트입니다.
VM 1대가 노드 1개입니다. VM마다 Docker 엔진과 DSMon Agent(Java)가 하나씩 돌고, 서로 다른 VM에 있는 Sock Shop 서비스는
Docker Swarm overlay 네트워크 `sockshop`으로 통신합니다. Swarm은 **네트워크용으로만** 씁니다. 서비스는 swarm service가 아니라
지금과 같은 compose 컨테이너로 띄우므로 Agent 코드와 대상 앱은 바꾸지 않습니다.

```
 vm-1 (node-1 + control)            vm-2 (node-2)                  vm-3 (node-3)  ← 장애 대상
 ┌───────────────────────────┐      ┌──────────────────────┐       ┌──────────────────────┐
 │ edge-router front-end     │      │ carts carts-db       │       │ shipping queue-master│
 │ catalogue(-db) user(-db)  │      │ orders orders-db     │       │ rabbitmq payment     │
 │ collector :8080  loadgen  │      │                      │       │                      │
 │ agent node-1              │      │ agent node-2         │       │ agent node-3         │
 └────────────┬──────────────┘      └──────────┬───────────┘       └──────────┬───────────┘
              └──────────── overlay "sockshop" (VXLAN 4789/udp) ────────────────┘
```

## 1. VM 만들기 (BoanLab)

| VM | 권장 사양 | 비고 |
|---|---|---|
| vm-1 | 4 vCPU / 8 GB / 30 GB | node-1 서비스 6개 + collector + loadgen |
| vm-2 | 2–4 vCPU / 6–8 GB / 30 GB | JVM 서비스 2개(carts, orders) |
| vm-3 | 2–4 vCPU / 6–8 GB / 30 GB | JVM 서비스 2개(shipping, queue-master) |

- OS: Ubuntu 22.04 또는 24.04. 세 VM은 **같은 사설 네트워크**에 둡니다.
- 보안 그룹(방화벽)에서 VM끼리 다음을 허용합니다: `2377/tcp`, `7946/tcp`, `7946/udp`, `4789/udp`, `22/tcp`.
  대시보드를 보려면 vm-1의 `8080/tcp`를 내 PC에서 열거나 SSH 터널(`ssh -L 8080:localhost:8080 ubuntu@<vm-1>`)을 씁니다.
- 아래에서 `<IP1> <IP2> <IP3>`는 각 VM의 **사설 IP**입니다(`ip -4 addr`).

## 2. 모든 VM 공통

```bash
git clone <이 저장소> dsmon && cd dsmon          # 또는 scp -r 로 폴더 복사
sh deploy/multi-vm/setup-vm.sh                    # Docker, compose, /opt/dsmon/node-fault.sh, NTP
exit                                              # 다시 로그인해야 docker 그룹이 적용됨
```

## 3. Swarm과 overlay 네트워크 (네트워크용)

```bash
# vm-1
docker swarm init --advertise-addr <IP1>
docker swarm join-token worker                    # 출력된 join 명령을 복사
# OpenStack 사설망은 MTU가 보통 1450이라 VXLAN 헤더(50 B)를 빼고 1400으로 맞춥니다
docker network create -d overlay --attachable --subnet 172.30.0.0/16 \
  --opt com.docker.network.driver.mtu=1400 sockshop

# vm-2, vm-3
docker swarm join --token <토큰> <IP1>:2377
```

## 4. 대상 앱 + 모니터 올리기

```bash
# vm-1
docker compose -f deploy/multi-vm/sockshop-multivm.yml --profile node-1 up -d
NODE=node-1 AGENT_ID=agent-1 docker compose -f deploy/multi-vm/monitor-multivm.yml --profile control --profile agent up -d --build

# vm-2
docker compose -f deploy/multi-vm/sockshop-multivm.yml --profile node-2 up -d
NODE=node-2 AGENT_ID=agent-2 docker compose -f deploy/multi-vm/monitor-multivm.yml --profile agent up -d --build

# vm-3
docker compose -f deploy/multi-vm/sockshop-multivm.yml --profile node-3 up -d
NODE=node-3 AGENT_ID=agent-3 docker compose -f deploy/multi-vm/monitor-multivm.yml --profile agent up -d --build

# vm-1: 사용자 트래픽 + 실험 도구 이미지(Java)
docker compose -f monitor/docker-compose.loadgen.yml up -d --build
docker build -t dsmon/tools:latest monitor/tools
```

확인: `sh monitor/tools/dsmon.sh multivm status` → 노드 3/3 UP, 서비스 14/14 UP.
쇼핑몰은 vm-1의 `:8079`입니다. 처음 기동 후 JVM 서비스가 뜨기까지 1–2분 걸리고, collector의 baseline warm-up(45 s)이 있으므로
**모두 UP이 된 뒤 2분 정도 기다렸다가** 실험합니다.

## 5. E5 실험 (vm-1에서 실행)

vm-1에서 vm-3으로 비밀번호 없이 SSH가 되어야 합니다(`ssh-keygen` 후 `ssh-copy-id ubuntu@<IP3>`, vm-3에서 `sudo`가 비밀번호 없이 되어야 함).

실행기는 Java 도구 컨테이너(`dsmon/tools`) 안에서 돌고, vm-3에는 vm-1 사용자의 SSH 키로 접속합니다.

```bash
export NODE3_SSH="ssh -i /ssh/id_ed25519 -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null $USER@<IP3>"
export PEERS="<IP1> <IP2>" DSMON_DOCKER_OPTS="-v $HOME/.ssh:/ssh:ro"
sh monitor/tools/dsmon.sh multivm E5c_agent_stop:3 E5b_partition:3 E5a_node_crash:3
```

| 실험 | vm-3에서 실제로 일어나는 일 | 기대 판정 |
|---|---|---|
| E5a 노드 crash | `sysrq b`: 커널이 sync·shutdown 없이 즉시 리셋되고 VM이 재부팅. Docker가 restart 정책으로 컨테이너를 다시 띄움 | heartbeat_lost, node DOWN, node-3 서비스 4개 UNREACHABLE(증상) |
| E5b 노드 격리 | iptables로 vm-1·vm-2와의 모든 트래픽(overlay 포함) DROP, SSH만 허용. 40 s 뒤 vm-3이 스스로 복구 | E5a와 같음(바깥에서는 crash와 구분 불가) |
| E5c agent만 장애 | agent 컨테이너만 정지, 워크로드는 정상 | node UNREACHABLE, **서비스 상태 변화 0건** |

결과는 `results/experiments_multivm/*.json`과 `summary.jsonl`에 저장됩니다. 각 파일에는 주입·탐지·복구 시각,
node-3과 서비스들의 상태 전이 타임라인(`state_timeline`), incident 원문과 분류(expected/symptom/unexpected/before/aftershock)가 들어갑니다.
이 폴더를 내 PC 저장소로 복사해 오면 보고서에 반영합니다(`scp -r ubuntu@<IP1>:dsmon/results/experiments_multivm results/`).

- 특정 회차만 다시 돌릴 때는 `REP_START=3 sh monitor/tools/dsmon.sh multivm E5a_node_crash:1`처럼 시작 번호를 줍니다(기존 파일을 덮어쓰지 않음).
- 집계: `sh monitor/tools/dsmon.sh multivm summary` → 표 행과 회차별 상태 전이.
- E5a에서 복구 지연은 "VM이 다시 SSH에 응답한 시각"부터 잽니다. 재부팅 시간 자체는 `t_node_back - t_inject`로 따로 남습니다.
- vm-3 시각(격리 해제 시각)은 SSH 왕복으로 잰 시계 차이(`vm3_clock_offset_s`)로 보정해 collector 시계로 바꿉니다.

## 6. 정리

```bash
# 각 VM (N = 그 VM의 노드 번호)
NODE=node-N AGENT_ID=agent-N docker compose -f deploy/multi-vm/monitor-multivm.yml --profile control --profile agent down
docker compose -f deploy/multi-vm/sockshop-multivm.yml --profile node-1 --profile node-2 --profile node-3 down
docker swarm leave --force
```
