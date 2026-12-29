package com.nhnacademy.book_server.service;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Testcontainers로 띄운 일회용 Redis에서 실제 동작을 검증하는 통합 테스트 (mvn verify, Docker 필요).
 * 접속 정보는 컨테이너에서만 가져오므로 로컬/운영 Redis에는 접근하지 않는다.
 */
@Testcontainers
class BookRankingServiceIT {

    private static final int REQUESTS = 100;
    private static final String DAILY_KEY = "daily_ranking:20260110";
    private static final String WEEKLY_KEY = "weekly_ranking:20260110";
    private static final String BUILT_KEY = "weekly_ranking_built:20260110";

    @Container
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;

    private final MutableClock clock = new MutableClock("2026-01-10T12:00:00");
    private final BookRankingService rankingService = new BookRankingService(redisTemplate, clock);

    @BeforeAll
    static void connect() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
        redisTemplate = new StringRedisTemplate(connectionFactory);
    }

    @AfterAll
    static void disconnect() {
        connectionFactory.destroy();
    }

    @BeforeEach
    void resetRedis() {
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushAll();
            connection.serverCommands().resetConfigStats();
            return null;
        });
    }

    @Test
    @DisplayName("동일 사용자가 100건 동시 조회하면 점수는 1만 증가")
    void sameMemberConcurrently() throws Exception {
        List<Boolean> counted = runConcurrently(i -> () -> rankingService.recordView(1L, 7L));

        assertThat(counted).filteredOn(Boolean::booleanValue).hasSize(1);
        assertThat(score(DAILY_KEY, 1L)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("서로 다른 사용자 100명이 동시 조회하면 점수는 100 증가")
    void differentMembersConcurrently() throws Exception {
        List<Boolean> counted = runConcurrently(i -> () -> rankingService.recordView(1L, (long) i));

        assertThat(counted).hasSize(REQUESTS).containsOnly(true);
        assertThat(score(DAILY_KEY, 1L)).isEqualTo(100.0);
    }

    @Test
    @DisplayName("중복 확인 키는 자정까지, 일간 랭킹은 8일간 유지")
    void viewTtl() {
        rankingService.recordView(1L, 7L);

        assertThat(ttlMillis("view_log:20260110:1:7"))
                .isBetween(TimeUnit.HOURS.toMillis(12) - 5_000, TimeUnit.HOURS.toMillis(12));
        assertThat(ttlMillis(DAILY_KEY))
                .isBetween(TimeUnit.DAYS.toMillis(8) - 5_000, TimeUnit.DAYS.toMillis(8));
    }

    @Test
    @DisplayName("자정에 중복 확인 키가 실제로 만료되고 다음 날 다시 집계")
    void viewLogExpiresAtMidnight() throws Exception {
        clock.set("2026-01-10T23:59:59.500");
        assertThat(rankingService.recordView(1L, 7L)).isTrue();
        assertThat(rankingService.recordView(1L, 7L)).isFalse();

        awaitExpired("view_log:20260110:1:7");
        clock.set("2026-01-11T00:00:00");

        assertThat(rankingService.recordView(1L, 7L)).isTrue();
        assertThat(score(DAILY_KEY, 1L)).isEqualTo(1.0);
        assertThat(score("daily_ranking:20260111", 1L)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("최근 7일만 합산하고 limit에 맞는 순위를 반환")
    void sumsLastSevenDays() {
        addScore("20260110", 1L, 3);
        addScore("20260104", 2L, 2);
        addScore("20260107", 2L, 2);
        addScore("20260108", 3L, 1);
        addScore("20260103", 3L, 100); // 7일 범위 밖

        assertThat(rankingService.getWeeklyTopBookIds(10)).containsExactly(2L, 1L, 3L);
        assertThat(rankingService.getWeeklyTopBookIds(2)).containsExactly(2L, 1L);
        assertThat(rankingService.getWeeklyTopBookIds(1)).containsExactly(2L);
        assertThat(unionCalls()).isEqualTo(1);
    }

    @Test
    @DisplayName("캐시를 재사용하는 동안 TTL을 연장하지 않고, 만료되면 재집계")
    void reusesCacheUntilExpired() throws Exception {
        addScore("20260110", 1L, 1);
        assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(1L);
        long firstTtl = ttlMillis(WEEKLY_KEY);
        assertThat(firstTtl).isBetween(TimeUnit.MINUTES.toMillis(10) - 5_000, TimeUnit.MINUTES.toMillis(10));

        addScore("20260110", 2L, 5);
        Thread.sleep(50);
        assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(1L);
        assertThat(ttlMillis(WEEKLY_KEY)).isLessThan(firstTtl);
        assertThat(unionCalls()).isEqualTo(1);

        // 10분을 기다리지 않도록 남은 TTL만 줄여 실제 만료를 발생시킴
        redisTemplate.expire(BUILT_KEY, 100, TimeUnit.MILLISECONDS);
        redisTemplate.expire(WEEKLY_KEY, 100, TimeUnit.MILLISECONDS);
        awaitExpired(BUILT_KEY);
        awaitExpired(WEEKLY_KEY);

        assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(2L, 1L);
        assertThat(unionCalls()).isEqualTo(2);
    }

    @Test
    @DisplayName("데이터가 없어도 한 번만 집계")
    void emptyResultIsCached() {
        assertThat(rankingService.getWeeklyTopBookIds(5)).isEmpty();
        assertThat(rankingService.getWeeklyTopBookIds(5)).isEmpty();

        assertThat(unionCalls()).isEqualTo(1);
        assertThat(ttlMillis(BUILT_KEY)).isPositive();
    }

    @Test
    @DisplayName("날짜가 바뀌면 캐시가 남아 있어도 새로 집계")
    void rebuildsOnDateChange() {
        addScore("20260104", 1L, 10); // 11일에는 7일 범위를 벗어남
        addScore("20260110", 2L, 1);
        assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(1L, 2L);

        clock.set("2026-01-11T00:00:00");

        assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(2L);
    }

    @Test
    @DisplayName("캐시가 없을 때 100건이 동시에 요청해도 한 번만 집계하고 모두 같은 결과를 반환")
    void preventsCacheStampede() throws Exception {
        addScore("20260110", 1L, 1);
        addScore("20260109", 2L, 2);

        List<List<Long>> results = runConcurrently(i -> () -> rankingService.getWeeklyTopBookIds(5));

        assertThat(results).hasSize(REQUESTS).containsOnly(List.of(2L, 1L));
        assertThat(unionCalls()).isEqualTo(1);
    }

    private static <T> List<T> runConcurrently(IntFunction<Callable<T>> taskFactory) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(REQUESTS);
        try {
            CountDownLatch ready = new CountDownLatch(REQUESTS);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 1; i <= REQUESTS; i++) {
                Callable<T> task = taskFactory.apply(i);
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return task.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(20, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private static void addScore(String date, Long bookId, double score) {
        redisTemplate.opsForZSet().incrementScore("daily_ranking:" + date, String.valueOf(bookId), score);
    }

    private static Double score(String key, Long bookId) {
        return redisTemplate.opsForZSet().score(key, String.valueOf(bookId));
    }

    private static long ttlMillis(String key) {
        return redisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
    }

    private static void awaitExpired(String key) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (Boolean.TRUE.equals(redisTemplate.hasKey(key))) {
            assertThat(System.nanoTime()).as("%s 만료 대기", key).isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    // Redis 서버가 실제로 실행한 ZUNIONSTORE 횟수
    private static int unionCalls() {
        Properties stats = redisTemplate.execute(
                (RedisCallback<Properties>) (RedisConnection connection) -> connection.serverCommands().info("commandstats"));
        String stat = stats.getProperty("cmdstat_zunionstore", "calls=0,");
        return Integer.parseInt(stat.substring("calls=".length(), stat.indexOf(',')));
    }
}
