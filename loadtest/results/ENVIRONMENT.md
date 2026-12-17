# 부하 테스트 실행 환경

> 자동 생성 파일 (`make env`, 2026-12-17 17:15 기준). 환경이 바뀌면 다시 실행하세요.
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
| 기종 | MacBookPro18,3 |
| 칩 | Apple M1 Pro |
| CPU 코어 | 10 (성능 8 + 효율 2) |
| 메모리 | 16 GB |
| OS | macOS 26.6 |
| Java (PATH 기준, 빌드는 17 toolchain) | 17.0.11 |

## Docker
| 항목 | 값 |
| --- | --- |
| Docker Desktop | 4.21.0 |
| Docker Engine | 24.0.2 (linux/arm64) |
| 가상머신에 준 CPU | 8 |
| 가상머신에 준 메모리 | 7 GB |

모든 컨테이너가 이 가상머신의 CPU·메모리를 **나눠 쓴다** (컨테이너별 제한 없음).

| 컨테이너 | 이미지 | 상태 | CPU 제한 | 메모리 제한 |
| --- | --- | --- | --- | --- |
| lab-mysql | mysql:8.0 | running | 제한 없음 | 제한 없음 |
| lab-redis | redis:7.4-alpine | running | 제한 없음 | 제한 없음 |
| lab-prometheus | prom/prometheus:v2.54.1 | running | 제한 없음 | 제한 없음 |
| lab-grafana | grafana/grafana:11.2.2 | running | 제한 없음 | 제한 없음 |
| (실행 때만) lab-k6 | grafana/k6:0.54.0 | 부하 테스트 중에만 | 제한 없음 | 제한 없음 |

## 앱 (Spring Boot, 호스트에서 IntelliJ 또는 `make run`)
| 항목 | 값 | 의미 |
| --- | --- | --- |
| HikariCP 최대 커넥션 | 10 | 동시에 DB를 쓰는 요청 수 상한 |
| 커넥션 대기 제한 | 3000ms | 넘으면 503 |
| Tomcat 최대 스레드 | 200 | 동시에 처리하는 요청 수 상한 |
| Tomcat accept-count | 100 | 스레드가 다 차면 OS가 대기시키는 연결 수 |

## MySQL
| 항목 | 값 | 의미 |
| --- | --- | --- |
| 버전 | 8.0.36 | |
| innodb_flush_log_at_trx_commit | 1 | 1 = 커밋마다 redo 로그를 디스크에 fsync (가장 안전, 가장 느림) |
| sync_binlog | 1 | 1 = 커밋마다 binlog도 fsync |
| log_bin | 1 | 1 = binlog 켜짐 (복제·복구용, 커밋 비용 추가) |
| innodb_buffer_pool_size | 128 MB | 기본값. 데이터가 작아서 이 실험엔 충분 |
| 격리 수준 | REPEATABLE-READ | |
| max_connections | 300 | |
| innodb_lock_wait_timeout | 5s | 락을 이만큼 못 받으면 실패 |

## Redis
| 항목 | 값 |
| --- | --- |
| 버전 | 7.4.12 |

## 부하 테스트 중 자원 보기
```bash
docker stats lab-mysql lab-redis
```
CPU가 100%(코어 1개 기준) 근처에 붙어 있으면 그 컨테이너가 병목이다.
