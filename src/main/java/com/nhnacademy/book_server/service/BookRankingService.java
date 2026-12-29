package com.nhnacademy.book_server.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * Redis 기반 도서 조회수 집계 및 주간 랭킹 관리.
 *
 * <pre>
 * view_log:{yyyyMMdd}:{bookId}:{memberId}  회원의 당일 조회 여부 (String, 자정까지)
 * daily_ranking:{yyyyMMdd}                 일간 조회수 (Sorted Set, 8일)
 * weekly_ranking:{yyyyMMdd}                최근 7일 합산 결과 (Sorted Set, 10분)
 * weekly_ranking_built:{yyyyMMdd}          주간 집계 완료 표시 (String, 10분)
 * </pre>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BookRankingService {

    private static final String VIEW_LOG_KEY_PREFIX = "view_log:";
    private static final String DAILY_RANKING_KEY_PREFIX = "daily_ranking:";
    private static final String WEEKLY_RANKING_KEY_PREFIX = "weekly_ranking:";
    private static final String WEEKLY_BUILT_KEY_PREFIX = "weekly_ranking_built:";
    private static final String MARKER_VALUE = "1";

    private static final int WEEKLY_RANKING_DAYS = 7;
    private static final Duration DAILY_RANKING_TTL = Duration.ofDays(8);
    private static final Duration WEEKLY_RANKING_TTL = Duration.ofMinutes(10);

    // 중복 확인 키만 저장되고 점수는 오르지 않는 부분 실패를 막기 위해 하나의 스크립트로 실행
    private static final RedisScript<Long> RECORD_VIEW_SCRIPT = RedisScript.of("""
            if redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', ARGV[2]) then
                redis.call('ZINCRBY', KEYS[2], 1, ARGV[3])
                redis.call('PEXPIRE', KEYS[2], ARGV[4])
                return 1
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final Clock clock;

    /**
     * 회원의 도서 조회를 기록한다. 같은 회원이 같은 도서를 하루에 여러 번 조회해도 1회만 집계한다.
     *
     * @return 이번 조회로 점수가 증가했으면 true
     */
    public boolean recordView(Long bookId, Long memberId) {
        // 날짜와 만료 시간이 자정을 사이에 두고 어긋나지 않도록 현재 시각은 한 번만 읽는다
        ZonedDateTime now = ZonedDateTime.now(clock);
        String date = format(now.toLocalDate());

        String viewLogKey = VIEW_LOG_KEY_PREFIX + date + ":" + bookId + ":" + memberId;

        Long counted = redisTemplate.execute(
                RECORD_VIEW_SCRIPT,
                List.of(viewLogKey, DAILY_RANKING_KEY_PREFIX + date),
                MARKER_VALUE,
                String.valueOf(millisUntilMidnight(now)),
                String.valueOf(bookId),
                String.valueOf(DAILY_RANKING_TTL.toMillis())
        );

        return Long.valueOf(1L).equals(counted);
    }

    /**
     * 최근 7일간 조회수가 높은 순서대로 도서 ID를 반환한다.
     * 집계 결과가 캐시에 있으면 재사용하고, 없거나 만료된 경우에만 다시 합산한다.
     */
    public List<Long> getWeeklyTopBookIds(int limit) {
        LocalDate today = LocalDate.now(clock);
        String weeklyKey = WEEKLY_RANKING_KEY_PREFIX + format(today);
        String builtKey = WEEKLY_BUILT_KEY_PREFIX + format(today);

        List<Long> bookIds = readTopBookIds(weeklyKey, limit);
        if (!bookIds.isEmpty()) {
            return bookIds;
        }

        // 빈 Sorted Set은 Redis에 저장되지 않으므로, 집계 완료 표시로 '데이터 없음'과 '캐시 없음'을 구분
        // 위에서 읽은 직후 다른 요청이 집계를 마쳤을 수 있으므로 빈 결과로 단정하지 않고 다시 읽는다
        if (Boolean.TRUE.equals(redisTemplate.hasKey(builtKey))) {
            return readTopBookIds(weeklyKey, limit);
        }

        rebuildWeeklyRanking(today, weeklyKey, builtKey);
        return readTopBookIds(weeklyKey, limit);
    }

    private List<Long> readTopBookIds(String weeklyKey, int limit) {
        Set<String> bookIds = redisTemplate.opsForZSet().reverseRange(weeklyKey, 0, limit - 1L);
        if (bookIds == null) {
            return List.of();
        }
        return bookIds.stream().map(Long::valueOf).toList();
    }

    /**
     * WATCH + MULTI/EXEC로 재집계한다.
     * 동시에 캐시 미스가 발생해도 먼저 EXEC한 요청만 합산하고, 나머지는 EXEC가 취소되어 그 결과를 읽는다.
     * 합산과 TTL 설정이 함께 적용되므로 만료되지 않는 랭킹 키가 남지 않는다.
     */
    private void rebuildWeeklyRanking(LocalDate today, String weeklyKey, String builtKey) {
        List<String> dailyKeys = IntStream.range(0, WEEKLY_RANKING_DAYS)
                .mapToObj(daysAgo -> DAILY_RANKING_KEY_PREFIX + format(today.minusDays(daysAgo)))
                .toList();

        redisTemplate.execute(new SessionCallback<Void>() {
            @Override
            @SuppressWarnings("unchecked")
            public <K, V> Void execute(RedisOperations<K, V> operations) throws DataAccessException {
                RedisOperations<String, String> ops = (RedisOperations<String, String>) operations;

                ops.watch(builtKey);
                if (Boolean.TRUE.equals(ops.hasKey(builtKey))) {
                    ops.unwatch();
                    return null;
                }

                ops.multi();
                // 완료 표시가 랭킹보다 늦게 만료되면 빈 결과로 오인하므로 먼저 저장
                ops.opsForValue().set(builtKey, MARKER_VALUE, WEEKLY_RANKING_TTL);
                ops.opsForZSet().unionAndStore(
                        dailyKeys.getFirst(), dailyKeys.subList(1, dailyKeys.size()), weeklyKey);
                ops.expire(weeklyKey, WEEKLY_RANKING_TTL);
                ops.exec();
                log.debug("주간 랭킹 재집계 시도: {}", weeklyKey);
                return null;
            }
        });
    }

    // Redis는 0 이하의 만료 시간을 허용하지 않으므로 자정 직전에도 최소 1ms를 보장
    private static long millisUntilMidnight(ZonedDateTime now) {
        ZonedDateTime midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.getZone());
        return Math.max(1L, Duration.between(now, midnight).toMillis());
    }

    private static String format(LocalDate date) {
        return date.format(DateTimeFormatter.BASIC_ISO_DATE);
    }
}
