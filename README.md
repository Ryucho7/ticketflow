# TicketFlow · 공연 예매 실습

**두 사람이 동시에 B3를 눌렀을 때 누가 예매할 수 있을까요?** 공연 3편의 48석을 다른 방문자와 공유합니다. 연석을 한 번에 선택하고, 놓친 좌석과 완료한 예매가 어떻게 표시되는지 확인하세요.

[예매 체험](https://ryucho7.github.io/ticketflow/) · [소스 비교와 면접 연습 18단계](https://ryucho7.github.io/ticketflow/guide.html) · [포트폴리오](https://ryucho7.github.io/#ticketflow)

## 1분 체험

1. 공연을 검색하고 빈 좌석 1~4개를 선택합니다. 이때는 아직 다른 방문자도 같은 자리를 고를 수 있습니다.
2. **5분간 좌석 선점**을 누릅니다. 여러 좌석 중 하나라도 충돌하면 전체 선택이 거절됩니다.
3. **모의 결제하기**로 예매를 확정합니다. 같은 탭에서 새로고침해 내역을 확인하세요. 가상 공연이며 돈이 청구되지 않습니다.
4. 취소하면 다음 사람이 바로 고를 수 있습니다. 체험에서 확정한 좌석은 15분 후 다시 열립니다. 체험 기록의 보관 기간과 좌석의 점유 시간은 다릅니다.

브라우저 탭의 임의 키로 내 예매를 구분합니다. 탭을 닫거나 저장 공간을 지우면 기존 내역을 복구할 수 없습니다. 회원 로그인과 실제 결제 정보는 사용하지 않습니다.

## 주문에서 예매로

[OrderFlow](https://github.com/Ryucho7/orderflow)는 상품 수량과 중복 주문을, [SettlementFlow](https://github.com/Ryucho7/settlementflow)는 정산 집계와 재처리를 다룹니다. 이번에는 **서로 다른 주문 번호로 같은 좌석을 요청하는 경우**도 막아야 합니다.

| 구간 | 코드에서 볼 점 |
|---|---|
| 01–03 시작과 설계 | [TicketApi](src/main/java/io/github/ryucho7/ticketflow/TicketApi.java)가 입력을 검사하고 [Concert](src/main/java/io/github/ryucho7/ticketflow/Concert.java)가 가격을 계산합니다. |
| 04–07 좌석 경쟁 | [Gate](src/main/java/io/github/ryucho7/ticketflow/Gate.java)가 정렬한 좌석을 잠그고 [Reservations](src/main/java/io/github/ryucho7/ticketflow/Reservations.java)가 DB에서 소유권과 기한을 재검사합니다. |
| 08–12 알림과 복구 | [Payment](src/main/java/io/github/ryucho7/ticketflow/Payment.java)는 별도 트랜잭션에 승인 결과를 남기고 [Dispatch](src/main/java/io/github/ryucho7/ticketflow/Dispatch.java)는 저장된 이벤트를 처리합니다. |
| 13–16 부하와 배포 | [실험 환경](ops), [AWS 전용 스택](infra), [배포 자동화](.github/workflows/verify.yml)를 분리했습니다. |
| 17–18 사용 화면과 복습 | [React 화면](ui/main.tsx)과 [단계별 HTML](docs/TicketFlow_예매_실습_1단계부터_18단계까지.html)을 함께 보세요. |

## 서버가 요청을 처리하는 순서

공연 검색은 GET /api/shows, 좌석 지도는 GET /api/seats입니다. 방문자 키 X-Visit은 64자리 소문자 16진수이며 서버는 해시로 구분합니다. 탭의 키를 다른 사람과 공유하지 마세요.

- POST /api/enter의 rank가 0이면 입장 가능합니다. 양수는 대기 순번입니다.
- POST /api/hold는 UUID v4, 공연과 좌석을 받아 HELD를 반환합니다. HTTP 409이면 좌석과 기존 예매를 다시 확인합니다. 429이면 진입 제한을 확인합니다.
- POST /api/pay는 HELD에서 PAYING을 거쳐 모의 결제 결과를 반영합니다. 응답이 끊기면 GET /api/mine으로 기존 상태를 조회합니다. 새 예약이나 결제를 자동으로 반복하지 않습니다.
- POST /api/cancel은 본인 예매에만 적용됩니다. 상세 계약은 [서버](src/main/java/io/github/ryucho7/ticketflow/TicketApi.java)와 [호출부](ui/api.tsx)에서 확인할 수 있습니다.

| 실행 위치 | 구성과 한계 |
|---|---|
| 공개 체험 | GitHub Pages → 시드니 HTTPS API Gateway → Lambda → 전용 EC2의 Spring Boot, PostgreSQL, Redis. 화면이 보일 때 8초 간격으로 갱신합니다. 앱 안에서 공연을 검색하고 아웃박스 이벤트를 직접 처리합니다. |
| 로컬 전체 구성 | Compose로 Kafka, Elasticsearch, Prometheus, Grafana를 추가합니다. STOMP 알림과 주기적 조회를 함께 사용합니다. |
| 로컬 Kubernetes | 전용 kind 노드에서 앱 두 개가 DB와 Redis를 공유합니다. 메시지 브로커의 파드 간 팬아웃이나 노드 장애 복구를 검증한 구성은 아닙니다. |

## Windows에서 실행하기

Java 21, Docker Desktop의 Linux 컨테이너, Node.js 24가 필요합니다. 저장소 루트의 PowerShell에서 실행합니다. DB를 처음 만들 때 생성한 비밀번호는 같은 DB를 사용하는 동안 유지하고 Git에 저장하지 마세요.

```powershell
# Testcontainers가 테스트 전용 DB와 Redis를 시작합니다.
.\gradlew.bat test bootJar
# 새 로컬 실습 환경에 한해 비밀번호를 처음 한 번 설정합니다.
$env:TICKET_PASSWORD = [guid]::NewGuid().ToString("N")
$env:ENABLE_KAFKA = "true"
$env:SEARCH_URL = "http://search:9200"
docker compose --profile full up -d --build
# 서버와 검색 엔진의 기동 후 브라우저에서 http://localhost:5173 으로 접속합니다.
Set-Location ui
npm.cmd ci --ignore-scripts
npm.cmd run build
npx.cmd vite --host localhost --port 5173 --strictPort
```

공개 API와 로컬 API의 선택은 [api.tsx](ui/api.tsx)에 있습니다. 위의 localhost 주소로 접속해야 로컬 앱과 연결됩니다. 로컬에서 Prometheus는 http://127.0.0.1:19073 이고 Grafana는 http://127.0.0.1:13073 입니다. Grafana 초기 계정은 admin이고 비밀번호는 위 환경 변수 값입니다.

Vite를 Ctrl+C로 종료하고 같은 셸에서 저장소 루트로 돌아가 아래 명령으로 확인합니다.

```powershell
Set-Location ..
# 로컬 전용 좌석 조회 부하 실험
docker compose --profile load run --rm --no-deps k6
# 볼륨을 삭제하지 않고 실습 종료
docker compose --profile full stop
```

## 22단계 · k6로 비교한 48석 조회

[단계별 학습과 재현 명령](https://ryucho7.github.io/performance.html#run) · [실행 코드](ops/load22/run.py) · [측정 원자료](ops/load22/results.json)

기존 004965d와 개선본은 동일한 SQL로 48행을 조회합니다. 개선본은 JdbcTemplate으로 조회 행을 바로 응답으로 만들고 단가 계산용 임시 목록을 없앴습니다. 공개 API에는 부하를 보내지 않았습니다.

| 로컬 1,000 VU | 기존 | 개선본 |
| --- | ---: | ---: |
| 초당 좌석표 조회 | 5,425.42 | 5,929.31 |
| p95 | 58.74 ms | 49.51 ms |
| p99 | 105.51 ms | 71.43 ms |
| 요청당 앱 CPU | 0.365 ms | 0.314 ms |

두 회차에서 지표별 산술평균을 구했습니다. 기존 → 개선 → 개선 → 기존 순서로 앱을 다시 띄워 18초씩 예열하고 매번 10·100·500·1,000 VU를 각각 12초 측정했습니다. 응답마다 150ms를 쉽니다. 100 VU의 p99는 늘고 500 VU의 처리량은 감소했습니다. 16개 구간의 [좌석 조회](ops/load22/seats.js) 총 465,175건에서 실패와 본문 불일치는 0건이었습니다. 실제 AWS 동시 예매 용량으로 해석할 수 없습니다.

별도 빈 DB에서 [40명 선점 경쟁](ops/load22/race.js)을 한 번 실행했습니다. HTTP 200 한 건과 409 서른아홉 건을 확인했고 배정 좌석·예약·이벤트는 각각 한 건, 모의 결제는 0건이었습니다.

## 23단계 · Redis 캐싱과 장애 대응

[캐시 수명 체험과 재현 명령](https://ryucho7.github.io/cache.html) · [실험 코드](ops/cache23/bench.py) · [실측 JSON](ops/cache23/results.json)

Spring 앱의 `GET /api/availability`는 기존 X-Visit 검사를 거쳐 공연별 잔여석을 요약합니다. 공개 중계기에는 이 경로를 추가하지 않았습니다. 응답의 sampledAtMs는 집계 시작 시각이며 shows에는 show, free, total만 담습니다. 실제 좌석표와 선점은 기존 경로를 사용합니다.

앱 메모리는 250ms, Redis는 집계 시작 후 최대 3초 동안 재사용합니다. Redis 오류 시 2초간 우회하며 메모리 만료 시 DB에서 읽습니다. 입장과 선점 잠금은 우회하지 않습니다. `TICKET_SUMMARYCACHE=false`는 요약 캐시만 끕니다.

| 로컬 500 VU · 각 12초 | 요청 | 집계 SQL | p95 |
| --- | ---: | ---: | ---: |
| 캐시 끔 | 36,183 | 36,183 | 48.85 ms |
| 캐시 켬 | 38,357 | 4 | 3.81 ms |
| Redis 중단 | 39,500 | 40 | 4.36 ms |
| Redis 복구 | 38,984 | 4 | 2.61 ms |

네 구간 153,024건에서 응답 검사 실패 0건을 확인했습니다. 메모리와 Redis를 함께 켰고 한 PC에서 한 번씩 측정했습니다. Redis 단독 효과나 AWS 성능으로 일반화하지 않습니다. 별도 실험에서 Redis 중단 중 좌석표 조회는 200, 신규 선점은 503이었으며 추가 예약은 없었습니다.

## 24~28단계 · 성능과 장애 대응

[통합 포트폴리오](https://ryucho7.github.io/reliability.html) · [실측 결과](ops/reliability/results.json) · [재현 순서](https://ryucho7.github.io/reliability.html#run)

| 실습 | 검증한 범위 |
| --- | --- |
| [24 · PostgreSQL](https://ryucho7.github.io/query.html) | [합성 예약 30만 건](ops/reliability/plan.py)의 만료 조회에서 반환 순서와 100개 ID를 대조했습니다. 실행 시간 중앙값은 7.009 → 0.050ms였습니다. |
| [25 · Kafka](https://ryucho7.github.io/events.html) | [단일 브로커](ops/reliability/events.py)에서 10,103건을 두 번 읽고 정상 기록 10,000건과 격리 위치 3개를 확인했습니다. 감사 소비만 수행하며 주문과 결제를 재전송하지 않습니다. |
| [26 · Saga](https://ryucho7.github.io/saga.html) | [PostgreSQL 두 대](src/test/java/io/github/ryucho7/ticketflow/SagaTest.java)로 미확정·승인·거절·만료·취소와 금액 불일치를 실험합니다. 외부 결제사 호출은 없습니다. |
| [27 · 무중단 조회와 복귀](https://ryucho7.github.io/rollout.html) | [로컬 Nginx](ops/reliability/rollout.py)에서 23단계와 새 버전 사이를 전환했습니다. 421건 중 우회 6건, 실패 0건입니다. CI는 같은 후보 두 개로 배포 전에 재검증합니다. |

시드니의 기존 단일 서버는 기동 실패 시 이전 JAR로 복구하는 방식을 유지합니다. 교체 중 짧은 중단이 가능합니다. 두 버전 동시 운영과 강제 종료 실험은 로컬·CI에 한정합니다. Kafka는 로컬 선택 기능이며 7일을 넘긴 재처리는 중복 방지 기록 보존 기간을 별도로 확인해야 합니다.

## 검증한 범위

- [통합 테스트](src/test/java/io/github/ryucho7/ticketflow/TicketTest.java)에서 같은 좌석에 대한 12건의 동시 요청 중 한 건만 성공했습니다. 중복 요청, 만료, 승인 후 중단, 만료 후 승인 취소도 검사합니다.
- [k6](ops/load.js) 로컬 측정에서 가상 사용자 8명이 총 240회 조회했습니다. 좌석과 결제를 따로 읽을 때와 한 SQL로 읽을 때 모두 240회가 성공했습니다. 중앙값은 3.88 → 3.05ms, p95는 8.82 → 3.64ms였습니다. 이 결과는 해당 실습 환경의 조회 실험에 한정됩니다.
- 두 앱 파드에서 같은 좌석으로 한 번씩 요청해 성공 1건과 충돌 1건을 확인했습니다. 공개 사이트에서도 독립 브라우저 두 개의 좌석 경쟁, 새로고침 후 확정 내역, 취소 후 재개방을 확인했습니다.

[두 파드 실험과 시드니 배포 과정](docs/실습환경과_배포_절차.md)에서 실습 방법과 운영 한계를 확인하세요.
