package com.nhnacademy.book_server.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

/** Redis를 Mock으로 대체한 단위 테스트. 실제 Redis 동작은 BookRankingServiceIT에서 검증한다. */
@ExtendWith(MockitoExtension.class)
class BookRankingServiceTest {

    @Mock private StringRedisTemplate redisTemplate;
    @Mock private ValueOperations<String, String> valueOperations;
    @Mock private ZSetOperations<String, String> zSetOperations;

    private final MutableClock clock = new MutableClock("2026-01-10T12:00:00");
    private BookRankingService rankingService;

    @BeforeEach
    void setUp() {
        rankingService = new BookRankingService(redisTemplate, clock);
    }

    @Nested
    @DisplayName("조회수 집계")
    class RecordView {

        // 스크립트의 약속(첫 키만 점수 증가)을 흉내 내어 키 구성에 따른 집계 결과를 확인
        private final Set<String> viewLogs = new HashSet<>();
        private final Map<String, Integer> scores = new HashMap<>();
        private final List<Long> viewLogTtls = new ArrayList<>();
        private final List<Long> dailyTtls = new ArrayList<>();

        @BeforeEach
        void setUp() {
            given(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                    .willAnswer(invocation -> {
                        List<String> keys = invocation.getArgument(1);
                        viewLogTtls.add(Long.valueOf(invocation.getArgument(3)));
                        dailyTtls.add(Long.valueOf(invocation.getArgument(5)));
                        if (!viewLogs.add(keys.get(0))) {
                            return 0L;
                        }
                        scores.merge(keys.get(1) + "/" + invocation.getArgument(4), 1, Integer::sum);
                        return 1L;
                    });
        }

        @Test
        @DisplayName("동일 사용자의 동일 도서 첫 조회 시 점수 증가")
        void firstView() {
            assertThat(rankingService.recordView(1L, 7L)).isTrue();

            assertThat(viewLogs).containsExactly("view_log:20260110:1:7");
            assertThat(scores).isEqualTo(Map.of("daily_ranking:20260110/1", 1));
            assertThat(viewLogTtls).containsExactly(Duration.ofHours(12).toMillis());
            assertThat(dailyTtls).containsExactly(Duration.ofDays(8).toMillis());
        }

        @Test
        @DisplayName("동일 사용자의 동일 도서 반복 조회 시 점수 유지")
        void repeatedView() {
            rankingService.recordView(1L, 7L);

            assertThat(rankingService.recordView(1L, 7L)).isFalse();
            assertThat(scores).isEqualTo(Map.of("daily_ranking:20260110/1", 1));
        }

        @Test
        @DisplayName("서로 다른 사용자의 동일 도서 조회 시 각각 점수 증가")
        void differentMembers() {
            rankingService.recordView(1L, 7L);
            rankingService.recordView(1L, 8L);

            assertThat(scores).isEqualTo(Map.of("daily_ranking:20260110/1", 2));
        }

        @Test
        @DisplayName("동일 사용자의 서로 다른 도서 조회 시 각각 집계")
        void differentBooks() {
            rankingService.recordView(1L, 7L);
            rankingService.recordView(2L, 7L);

            assertThat(scores).isEqualTo(Map.of(
                    "daily_ranking:20260110/1", 1, "daily_ranking:20260110/2", 1));
        }

        @Test
        @DisplayName("날짜 변경 후 동일 도서 재조회 시 점수 증가")
        void nextDay() {
            clock.set("2026-01-10T23:59:59.999");
            rankingService.recordView(1L, 7L);
            clock.set("2026-01-11T00:00:00");

            assertThat(rankingService.recordView(1L, 7L)).isTrue();
            assertThat(scores).isEqualTo(Map.of(
                    "daily_ranking:20260110/1", 1, "daily_ranking:20260111/1", 1));
        }

        @Test
        @DisplayName("자정까지 1ms 미만이 남아도 만료 시간은 양수")
        void ttlIsAlwaysPositive() {
            clock.set("2026-01-10T23:59:59.999999");
            rankingService.recordView(1L, 7L);

            assertThat(viewLogTtls).containsExactly(1L);
        }
    }

    @Nested
    @DisplayName("주간 랭킹")
    class WeeklyRanking {

        private static final String WEEKLY_KEY = "weekly_ranking:20260110";
        private static final String BUILT_KEY = "weekly_ranking_built:20260110";

        @BeforeEach
        void setUp() {
            given(redisTemplate.opsForZSet()).willReturn(zSetOperations);
            lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
            lenient().when(redisTemplate.execute(any(SessionCallback.class))).thenAnswer(invocation ->
                    invocation.<SessionCallback<?>>getArgument(0).execute(redisTemplate));
        }

        @Test
        @DisplayName("캐시 미존재 시 최근 7일간의 점수를 합산하고 10분 TTL 적용")
        void cacheMiss() {
            given(zSetOperations.reverseRange(WEEKLY_KEY, 0, 4)).willReturn(Set.of(), ordered("20", "10"));

            assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(20L, 10L);

            InOrder inOrder = inOrder(redisTemplate, valueOperations, zSetOperations);
            inOrder.verify(redisTemplate).watch(BUILT_KEY);
            inOrder.verify(redisTemplate).multi();
            inOrder.verify(valueOperations).set(BUILT_KEY, "1", Duration.ofMinutes(10));
            inOrder.verify(zSetOperations).unionAndStore("daily_ranking:20260110", List.of(
                    "daily_ranking:20260109", "daily_ranking:20260108", "daily_ranking:20260107",
                    "daily_ranking:20260106", "daily_ranking:20260105", "daily_ranking:20260104"), WEEKLY_KEY);
            inOrder.verify(redisTemplate).expire(WEEKLY_KEY, Duration.ofMinutes(10));
            inOrder.verify(redisTemplate).exec();
        }

        @Test
        @DisplayName("캐시 존재 시 unionAndStore()를 호출하지 않고 TTL도 갱신하지 않음")
        void cacheHit() {
            given(zSetOperations.reverseRange(WEEKLY_KEY, 0, 4)).willReturn(ordered("20", "10"));

            assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(20L, 10L);

            verifyNoUnion();
            verify(redisTemplate, never()).expire(anyString(), any(Duration.class));
            verifyNoInteractions(valueOperations);
        }

        @Test
        @DisplayName("캐시 만료 후 재집계")
        void rebuildAfterExpiration() {
            given(zSetOperations.reverseRange(WEEKLY_KEY, 0, 4)).willReturn(
                    ordered("10"),          // 캐시 유효
                    Set.of(), ordered("20")); // 만료 -> 재집계 결과

            assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(10L);
            verifyNoUnion();

            assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(20L);
            verify(zSetOperations, times(1)).unionAndStore(anyString(), anyCollection(), anyString());
        }

        @Test
        @DisplayName("조회 데이터가 없으면 빈 리스트를 반환하고 반복 집계하지 않음")
        void noData() {
            given(zSetOperations.reverseRange(WEEKLY_KEY, 0, 4)).willReturn(Set.of());
            given(redisTemplate.hasKey(BUILT_KEY)).willReturn(false, false, true); // 조회, WATCH 이후, 두 번째 조회

            assertThat(rankingService.getWeeklyTopBookIds(5)).isEmpty();
            assertThat(rankingService.getWeeklyTopBookIds(5)).isEmpty();

            verify(zSetOperations, times(1)).unionAndStore(anyString(), anyCollection(), anyString());
        }

        @Test
        @DisplayName("WATCH 직후 다른 요청이 집계를 마쳤으면 중복 집계하지 않음")
        void builtByAnotherRequest() {
            given(zSetOperations.reverseRange(WEEKLY_KEY, 0, 4)).willReturn(Set.of(), ordered("10"));
            given(redisTemplate.hasKey(BUILT_KEY)).willReturn(false, true);

            assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(10L);

            verify(redisTemplate).unwatch();
            verifyNoUnion();
        }

        @Test
        @DisplayName("랭킹을 읽은 직후 다른 요청이 집계를 마쳤으면 빈 결과 대신 그 결과를 반환")
        void builtRightAfterFirstRead() {
            given(zSetOperations.reverseRange(WEEKLY_KEY, 0, 4)).willReturn(Set.of(), ordered("10"));
            given(redisTemplate.hasKey(BUILT_KEY)).willReturn(true);

            assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(10L);

            verifyNoUnion();
        }

        @Test
        @DisplayName("요청한 limit만큼만 Redis에서 조회")
        void limit() {
            given(zSetOperations.reverseRange(anyString(), anyLong(), anyLong())).willReturn(ordered("10"));

            rankingService.getWeeklyTopBookIds(1);
            rankingService.getWeeklyTopBookIds(20);

            verify(zSetOperations).reverseRange(WEEKLY_KEY, 0, 0);
            verify(zSetOperations).reverseRange(WEEKLY_KEY, 0, 19);
        }

        @Test
        @DisplayName("날짜 변경 시 전날 집계 대신 새로운 집계 결과 반환")
        void dateChanged() {
            given(zSetOperations.reverseRange(WEEKLY_KEY, 0, 4)).willReturn(ordered("10"));
            given(zSetOperations.reverseRange("weekly_ranking:20260111", 0, 4))
                    .willReturn(Set.of(), ordered("20"));

            assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(10L);
            clock.set("2026-01-11T00:00:00");
            assertThat(rankingService.getWeeklyTopBookIds(5)).containsExactly(20L);

            verify(zSetOperations).unionAndStore(
                    eq("daily_ranking:20260111"), anyCollection(), eq("weekly_ranking:20260111"));
        }

        private void verifyNoUnion() {
            verify(zSetOperations, never()).unionAndStore(anyString(), anyCollection(), anyString());
        }

        private Set<String> ordered(String... ids) {
            return new LinkedHashSet<>(List.of(ids));
        }
    }
}
