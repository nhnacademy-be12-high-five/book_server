# 📚 HIGH-FIVE | 온라인 도서 서비스

## 1. 프로젝트 소개

**HIGH-FIVE**는 사용자가 다양한 도서를 탐색하고 구매할 수 있는 온라인 서점입니다.

알라딘 Open API를 활용한 도서 정보 조회와 사용자 조회 데이터를 기반으로
인기 도서 랭킹을 제공하며, 도서 탐색부터 주문 및 결제까지 지원합니다.

- **개발 기간** : 2025.11 ~ 2026.01
- **참여 인원** : 7명
- **프로젝트 유형** : NHN Academy 팀 프로젝트
- **담당 역할** : 프론트엔드 / 도서 백엔드 개발

## 2. 기술 스택

| 구분 | 기술 스택 |
| --- | --- |
| Frontend | HTML, CSS, JavaScript, Thymeleaf |
| Backend | Java, Spring Boot, Spring Data JPA, JDBC |
| Database | MySQL, Redis |
| External API | 알라딘 Open API |
| Collaboration | Git, GitHub |

## 3. 개인 기여 영역

| 구분 | 담당 기능 |
| --- | --- |
| Frontend | 메인 페이지 신간 목록 및 도서 상세 페이지 |
| Frontend | 도서 좋아요 및 관리자 도서 등록 화면 |
| Backend | 도서 정보 조회 및 외부 API 연동 |
| Backend | 주간 인기 도서 랭킹 시스템 |
| Data Processing | 도서 자동 분류 및 카테고리 매핑 |
| Data Processing | 대용량 도서 데이터 배치 처리 |


## 4. 개인 리팩토링

팀 프로젝트 종료 후 기존 구현의 성능과 안정성을 개선하기 위해
개인 Fork 저장소에서 추가 리팩토링을 진행했습니다.

### 주요 개선 영역

- Redis 캐싱 전략 및 랭킹 조회 성능 개선
- Cache Stampede 방지를 위한 동시성 제어
- 사용자별 조회수 중복 집계 문제 개선
- Redis 장애 상황에서의 서비스 가용성 개선
- 단위 테스트 및 통합 테스트를 통한 데이터 정합성 검증

### Redis 인기 도서 랭킹 리팩토링

- 브랜치: [`refactor/redis-book-ranking`](https://github.com/hjStack/book_server/tree/refactor/redis-book-ranking)
- 변경 내역: [리팩토링 전과 비교](https://github.com/hjStack/book_server/compare/f88f61369d0c0502421e4fe318b57d0cddc2884d...refactor/redis-book-ranking)

| 문제 | 개선 |
| --- | --- |
| 조회할 때마다 7일치 랭킹을 `ZUNIONSTORE`로 다시 합산 | 합산 결과를 10분간 재사용하고, 만료된 경우에만 재집계 |
| 캐시 만료 시 동시 요청이 모두 재집계할 수 있음 | `WATCH` + `MULTI/EXEC`로 한 요청만 집계 |
| 중복 조회 키가 도서 단위라 하루에 한 명만 집계 | 회원·도서·날짜 단위로 중복 확인 (비회원은 집계 제외) |
| 중복 확인과 점수 증가가 분리되어 부분 실패 가능 | Lua 스크립트로 원자적 처리 |
| Redis 장애 시 도서 상세 조회도 실패 | 집계 실패는 로그만 남기고 상세 정보는 DB에서 응답 |

주간 랭킹은 최대 10분 전의 집계 결과일 수 있습니다.

#### 성능 측정 결과

**인기 도서 API** (`GET /api/books/popular?size=10`, 3회 측정의 중앙값)

| 동시 요청 | 구분 | 처리량 (req/s) | p50 | p95 |
| ---: | --- | ---: | ---: | ---: |
| 1 | 개선 전 | 72 | 13.4ms | 17.4ms |
| 1 | 개선 후 | 169 | 5.8ms | 7.4ms |
| 50 | 개선 전 | 155 | 341.2ms | 405.9ms |
| 50 | **개선 후** | **1,000** | **49.1ms** | **82.9ms** |

**랭킹 ID 조회만 비교** (HTTP·도서 정보 조회 제외, 동시 요청 50, 3회 측정의 중앙값)

| 방식 | 처리량 (req/s) | p50 | p95 |
| --- | ---: | ---: | ---: |
| MySQL 조회 로그 집계 | 40 | 1,426.7ms | 2,570.0ms |
| MySQL 일별 집계 테이블 | 226 | 218.4ms | 431.0ms |
| Redis 개선 전 (매번 합산) | 180 | 286.0ms | 304.6ms |
| **Redis 개선 후 (캐시 적중)** | **88,294** | **0.51ms** | **0.93ms** |

- 측정 환경: Apple M3 Pro, Java 21, Docker (`redis:7-alpine`, `mysql:8.0`), 2026-12-30
- 데이터: 도서 10,000권, 하루 조회 100,000건 × 7일
- 개선 후 수치는 랭킹 캐시가 있는 상태에서 측정했습니다.
- 부하 생성기와 서버, DB를 한 장비에서 실행했으므로 절대값보다 같은 조건의 전후 비교로 봐야 합니다.

#### 재현 방법

Java 21, Maven, Docker가 필요합니다. Redis와 MySQL은 Testcontainers가 자동으로 실행합니다.

```bash
git clone -b refactor/redis-book-ranking https://github.com/hjStack/book_server.git
cd book_server

mvn verify                                  # 단위 테스트 + 통합 테스트
mvn test -Dtest=PopularBooksApiBenchmark    # 인기 도서 API (개선 후)
mvn test -Dtest=BookRankingBenchmark        # 랭킹 조회 방식별 비교
```

결과는 콘솔의 `BENCH|`로 시작하는 줄에 출력됩니다. 개선 전 API는 리팩토링 전 커밋에 벤치마크 파일만 복사해 측정합니다.

```bash
B=src/test/java/com/nhnacademy/book_server/service/PopularBooksApiBenchmark.java
git worktree add --detach ../book_server-before f88f613
cp pom.xml ../book_server-before/ && cp $B ../book_server-before/$B
cd ../book_server-before && mvn test -Dtest=PopularBooksApiBenchmark
```

## 5. 관련 저장소

| Repository | Description |
| --- | --- |
| [HIGH-FIVE](https://github.com/nhnacademy-be12-high-five) | 팀 프로젝트 공식 GitHub |
| [Front Server](https://github.com/nhnacademy-be12-high-five/front_server) | 프론트엔드 서버 |
| [Book Server](https://github.com/nhnacademy-be12-high-five/book_server) | 도서 도메인 서버 |
| [Personal Fork](https://github.com/hjStack/book_server) | 개인 리팩토링 저장소 |
