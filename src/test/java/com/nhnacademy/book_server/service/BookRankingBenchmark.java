package com.nhnacademy.book_server.service;

import org.apache.commons.dbcp2.BasicDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 주간 랭킹 조회 방식별 성능 비교. 이름이 *Test/*IT가 아니므로 일반 빌드에서는 실행되지 않는다.
 * 실행: mvn test -Dtest=BookRankingBenchmark (Docker 필요)
 */
@Testcontainers
class BookRankingBenchmark {

    private static final int VIEWS_PER_DAY = 100_000;
    private static final int BOOKS = 10_000;
    private static final int LIMIT = 10;
    private static final int ROUNDS = 3;
    private static final Duration WARM_UP = Duration.ofMillis(700);
    private static final Duration MEASURE = Duration.ofMillis(2_500);

    @Container
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Container
    private static final GenericContainer<?> MYSQL = new GenericContainer<>("mysql:8.0")
            .withEnv("MYSQL_ROOT_PASSWORD", "test").withEnv("MYSQL_DATABASE", "bench")
            .withCommand("--innodb-buffer-pool-size=1G", "--cte-max-recursion-depth=1000000")
            .withExposedPorts(3306)
            .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*", 1))
            .withStartupTimeout(Duration.ofMinutes(2));

    private final MutableClock clock = new MutableClock("2026-01-10T12:00:00");

    @Test
    void compare() throws Exception {
        LettuceConnectionFactory factory =
                new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        StringRedisTemplate redis = new StringRedisTemplate(factory);

        try (BasicDataSource dataSource = new BasicDataSource()) {
            dataSource.setUrl("jdbc:mysql://%s:%d/bench?allowPublicKeyRetrieval=true&useSSL=false"
                    .formatted(MYSQL.getHost(), MYSQL.getMappedPort(3306)));
            dataSource.setUsername("root");
            dataSource.setPassword("test");
            dataSource.setMaxTotal(50);
            dataSource.setMaxIdle(50);
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            prepareData(jdbc, redis);

            BookRankingService improved = new BookRankingService(redis, clock);
            Map<String, Callable<List<Long>>> targets = new LinkedHashMap<>();
            targets.put("RDB 조회 로그 집계", () -> jdbc.queryForList("""
                    SELECT book_id FROM book_view WHERE view_date BETWEEN '2026-01-04' AND '2026-01-10'
                    GROUP BY book_id ORDER BY COUNT(*) DESC, book_id DESC LIMIT 10""", Long.class));
            targets.put("RDB 일별 집계 테이블", () -> jdbc.queryForList("""
                    SELECT book_id FROM book_view_daily WHERE view_date BETWEEN '2026-01-04' AND '2026-01-10'
                    GROUP BY book_id ORDER BY SUM(views) DESC, book_id DESC LIMIT 10""", Long.class));
            targets.put("Redis 개선 전", () -> legacyWeeklyTopBookIds(redis));
            targets.put("Redis 개선 후", () -> improved.getWeeklyTopBookIds(LIMIT));

            // 모든 방식이 같은 점수의 순위를 반환해야 비교가 성립
            List<Long> expected = scores(jdbc, targets.get("RDB 조회 로그 집계").call());
            for (Callable<List<Long>> target : targets.values()) {
                assertThat(scores(jdbc, target.call())).isEqualTo(expected);
            }

            for (int threads : new int[]{1, 50}) {
                for (int round = 1; round <= ROUNDS; round++) {
                    for (Map.Entry<String, Callable<List<Long>>> target : targets.entrySet()) {
                        run(target.getValue(), threads, WARM_UP);
                        redis.execute((RedisCallback<Void>) c -> {
                            c.serverCommands().resetConfigStats();
                            return null;
                        });
                        long[] nanos = run(target.getValue(), threads, MEASURE);
                        String union = redis.execute((RedisCallback<String>) c ->
                                c.serverCommands().info("commandstats").getProperty("cmdstat_zunionstore", "calls=0"));
                        System.out.printf(Locale.ROOT,
                                "BENCH|%s|threads=%d|round=%d|n=%d|rps=%.0f|p50=%.3fms|p95=%.3fms|p99=%.3fms|union %s%n",
                                target.getKey(), threads, round, nanos.length,
                                nanos.length / (MEASURE.toMillis() / 1000.0),
                                percentile(nanos, 50), percentile(nanos, 95), percentile(nanos, 99),
                                union.split(",usec=")[0]);
                    }
                }
            }
        } finally {
            factory.destroy();
        }
    }

    // 개선 전 BookService.getWeeklyPopularBooks()의 Redis 호출을 그대로 옮긴 코드
    private static List<Long> legacyWeeklyTopBookIds(StringRedisTemplate redis) {
        List<String> keys = IntStream.range(0, 7).mapToObj(i -> "daily_ranking:202601" + "%02d".formatted(10 - i)).toList();
        redis.opsForZSet().unionAndStore(keys.getFirst(), keys.subList(1, 7), "weekly_ranking");
        redis.expire("weekly_ranking", Duration.ofMinutes(10));
        return redis.opsForZSet().reverseRange("weekly_ranking", 0, LIMIT - 1).stream().map(Long::valueOf).toList();
    }

    private static void prepareData(JdbcTemplate jdbc, StringRedisTemplate redis) {
        jdbc.execute("CREATE TABLE book_view (view_date DATE, book_id BIGINT, member_id BIGINT, "
                + "PRIMARY KEY (view_date, book_id, member_id))");
        jdbc.execute("CREATE TABLE book_view_daily (view_date DATE, book_id BIGINT, views INT, "
                + "PRIMARY KEY (view_date, book_id))");
        for (int day = 4; day <= 10; day++) {
            // 인기 도서에 조회가 몰리도록 난수를 제곱해 분포를 치우치게 함 (시드 고정)
            jdbc.execute("""
                    INSERT INTO book_view
                    WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < %d)
                    SELECT '2026-01-%02d', 1 + FLOOR(POW(RAND(%d), 2) * %d), n FROM seq"""
                    .formatted(VIEWS_PER_DAY, day, day, BOOKS));
        }
        jdbc.execute("INSERT INTO book_view_daily SELECT view_date, book_id, COUNT(*) FROM book_view GROUP BY view_date, book_id");
        jdbc.execute("ANALYZE TABLE book_view, book_view_daily");
        redis.executePipelined((RedisCallback<Object>) connection -> {
            jdbc.query("SELECT DATE_FORMAT(view_date, '%Y%m%d') d, book_id, views FROM book_view_daily", rs -> {
                connection.zSetCommands().zAdd(("daily_ranking:" + rs.getString("d")).getBytes(),
                        rs.getInt("views"), rs.getString("book_id").getBytes());
            });
            return null;
        });
        System.out.printf("BENCH|data|book_view=%d|book_view_daily=%d%n",
                jdbc.queryForObject("SELECT COUNT(*) FROM book_view", Long.class),
                jdbc.queryForObject("SELECT COUNT(*) FROM book_view_daily", Long.class));
    }

    private static List<Long> scores(JdbcTemplate jdbc, List<Long> bookIds) {
        return bookIds.stream().map(id -> jdbc.queryForObject(
                "SELECT SUM(views) FROM book_view_daily WHERE book_id = ?", Long.class, id)).toList();
    }

    /** 각 스레드가 응답을 받는 즉시 다음 요청을 보내고, 정해진 시간 동안의 요청별 소요 시간을 정렬해 반환한다. */
    private static long[] run(Callable<?> target, int threads, Duration duration) throws Exception {
        try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
            long end = System.nanoTime() + duration.toNanos();
            List<Future<List<Long>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    List<Long> times = new ArrayList<>();
                    for (long start = System.nanoTime(); start < end; start = System.nanoTime()) {
                        target.call();
                        times.add(System.nanoTime() - start);
                    }
                    return times;
                }));
            }
            List<Long> all = new ArrayList<>();
            for (Future<List<Long>> future : futures) {
                all.addAll(future.get());
            }
            return all.stream().mapToLong(Long::longValue).sorted().toArray();
        }
    }

    private static double percentile(long[] sorted, int percentile) {
        return sorted[Math.max(0, (int) Math.ceil(sorted.length * percentile / 100.0) - 1)] / 1_000_000.0;
    }
}
