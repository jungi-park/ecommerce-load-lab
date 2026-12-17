#!/usr/bin/env bash
# 부하 테스트를 돌린 "환경"을 loadtest/results/ENVIRONMENT.md로 기록한다.
# 숫자(처리량, p99)는 PC 사양·Docker 자원·DB 설정에 크게 좌우되므로, 결과와 함께 남겨 둔다.
# 실행: make env   (인프라 컨테이너가 떠 있어야 DB·Redis 설정까지 기록된다)
#
# ⚠️ 공개 저장소에 올라가므로 호스트 이름, 사용자명, 시리얼 번호, IP 같은 개인 정보는 모으지 않는다.
set -u
cd "$(dirname "$0")/../.."
OUT=loadtest/results/ENVIRONMENT.md

val() { "$@" 2>/dev/null || echo "-"; }

# ── 호스트 (macOS 기준. 다른 OS면 '-'로 남음) ──
MODEL=$(val sysctl -n hw.model)
CHIP=$(val sysctl -n machdep.cpu.brand_string)
NCPU=$(val sysctl -n hw.ncpu)
PCORE=$(val sysctl -n hw.perflevel0.physicalcpu)
ECORE=$(val sysctl -n hw.perflevel1.physicalcpu)
MEM_GB=$(( $(val sysctl -n hw.memsize | tr -cd '0-9' || echo 0) / 1024 / 1024 / 1024 ))
OS="$(val sw_vers -productName) $(val sw_vers -productVersion)"

# ── Docker ──
DESKTOP=$(val defaults read /Applications/Docker.app/Contents/Info.plist CFBundleShortVersionString)
ENGINE=$(val docker version --format '{{.Server.Version}} ({{.Server.Os}}/{{.Server.Arch}})')
VM_CPU=$(val docker info --format '{{.NCPU}}')
VM_MEM_GB=$(( $(val docker info --format '{{.MemTotal}}' | tr -cd '0-9' || echo 0) / 1024 / 1024 / 1024 ))

containers() {
  for c in lab-mysql lab-redis lab-prometheus lab-grafana lab-kafka lab-elasticsearch; do
    # NanoCpus / Memory가 0이면 제한 없음 (가상머신 자원을 다른 컨테이너와 나눠 씀)
    docker inspect "$c" --format '| {{.Name}} | {{.Config.Image}} | {{.State.Status}} | {{.HostConfig.NanoCpus}} | {{.HostConfig.Memory}} |' 2>/dev/null \
      | sed -e 's#| /#| #' -e 's#| 0 |#| 제한 없음 |#g' -e 's#| 0 |#| 제한 없음 |#g'
  done
}

# ── MySQL / Redis 설정 ──
MYSQL=$(docker exec lab-mysql mysql -ulab -plab -N -e "SELECT @@version, @@innodb_flush_log_at_trx_commit, @@sync_binlog, @@log_bin, ROUND(@@innodb_buffer_pool_size/1024/1024), @@transaction_isolation, @@max_connections, @@innodb_lock_wait_timeout" 2>/dev/null)
read -r MY_VER MY_FLUSH MY_SYNCBIN MY_LOGBIN MY_BP MY_ISO MY_MAXCONN MY_LOCKWAIT <<<"${MYSQL:-- - - - - - - -}"
REDIS_VER=$(docker exec lab-redis redis-server --version 2>/dev/null | sed -E 's/.*v=([^ ]+).*/\1/')
K6_IMAGE=$(grep -A1 '^  k6:' docker-compose.yml | grep image | awk '{print $2}')

# ── 앱 (application.yml에서) ──
yml() { grep -E "^\s+$1:" src/main/resources/application.yml | head -1 | awk '{print $2}'; }
# PATH의 java 기준 (IntelliJ가 다른 JDK를 쓰면 다를 수 있음. 빌드는 Java 17 toolchain)
JAVA_VER=$(java -version 2>&1 | head -1 | sed -E 's/.*"([^"]+)".*/\1/')

cat > "$OUT" <<EOF
# 부하 테스트 실행 환경

> 자동 생성 파일 (\`make env\`, $(date '+%Y-%m-%d %H:%M') 기준). 환경이 바뀌면 다시 실행하세요.
> 결과 표: [README.md](README.md)

## ⚠️ 이 숫자를 읽을 때
모든 것(부하 발생기 k6, 앱, MySQL, Redis, 모니터링)이 **노트북 한 대**에서 돌아갑니다.
- MySQL은 Docker Desktop의 **리눅스 가상머신 안**에서 돈다 → 커밋할 때 디스크 쓰기(fsync)가 실제 서버 SSD보다 느리다
- 앱(호스트) ↔ MySQL(가상머신) 사이를 가상 네트워크로 오간다 → 왕복마다 비용
- k6가 400명을 흉내 내느라 쓰는 CPU를 앱·DB와 **나눠 쓴다**
그래서 **절대값(예: 성공 처리량 76/s)은 운영과 다르고**, 같은 환경에서 조건만 바꾼 **비교**가 의미 있다.

## 호스트
| 항목 | 값 |
| --- | --- |
| 기종 | $MODEL |
| 칩 | $CHIP |
| CPU 코어 | $NCPU (성능 $PCORE + 효율 $ECORE) |
| 메모리 | ${MEM_GB} GB |
| OS | $OS |
| Java (PATH 기준, 빌드는 17 toolchain) | $JAVA_VER |

## Docker
| 항목 | 값 |
| --- | --- |
| Docker Desktop | $DESKTOP |
| Docker Engine | $ENGINE |
| 가상머신에 준 CPU | $VM_CPU |
| 가상머신에 준 메모리 | ${VM_MEM_GB} GB |

모든 컨테이너가 이 가상머신의 CPU·메모리를 **나눠 쓴다** (컨테이너별 제한 없음).

| 컨테이너 | 이미지 | 상태 | CPU 제한 | 메모리 제한 |
| --- | --- | --- | --- | --- |
$(containers)
| (실행 때만) lab-k6 | $K6_IMAGE | 부하 테스트 중에만 | 제한 없음 | 제한 없음 |

## 앱 (Spring Boot, 호스트에서 IntelliJ 또는 \`make run\`)
| 항목 | 값 | 의미 |
| --- | --- | --- |
| HikariCP 최대 커넥션 | $(yml maximum-pool-size) | 동시에 DB를 쓰는 요청 수 상한 |
| 커넥션 대기 제한 | $(yml connection-timeout)ms | 넘으면 503 |
| Tomcat 최대 스레드 | $(yml max) | 동시에 처리하는 요청 수 상한 |
| Tomcat accept-count | $(yml accept-count) | 스레드가 다 차면 OS가 대기시키는 연결 수 |

## MySQL
| 항목 | 값 | 의미 |
| --- | --- | --- |
| 버전 | $MY_VER | |
| innodb_flush_log_at_trx_commit | $MY_FLUSH | 1 = 커밋마다 redo 로그를 디스크에 fsync (가장 안전, 가장 느림) |
| sync_binlog | $MY_SYNCBIN | 1 = 커밋마다 binlog도 fsync |
| log_bin | $MY_LOGBIN | 1 = binlog 켜짐 (복제·복구용, 커밋 비용 추가) |
| innodb_buffer_pool_size | ${MY_BP} MB | 기본값. 데이터가 작아서 이 실험엔 충분 |
| 격리 수준 | $MY_ISO | |
| max_connections | $MY_MAXCONN | |
| innodb_lock_wait_timeout | ${MY_LOCKWAIT}s | 락을 이만큼 못 받으면 실패 |

## Redis
| 항목 | 값 |
| --- | --- |
| 버전 | $REDIS_VER |

## 부하 테스트 중 자원 보기
\`\`\`bash
docker stats lab-mysql lab-redis
\`\`\`
CPU가 100%(코어 1개 기준) 근처에 붙어 있으면 그 컨테이너가 병목이다.
EOF
echo "환경 기록 → $OUT"
