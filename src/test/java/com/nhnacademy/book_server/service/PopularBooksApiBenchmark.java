package com.nhnacademy.book_server.service;

import com.nhnacademy.book_server.entity.Book;
import com.nhnacademy.book_server.repository.BookRepository;
import com.nhnacademy.book_server.repository.ElasticRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 주간 인기 도서 API(GET /api/books/popular)의 HTTP 부하 측정. 이름이 *Test, *IT가 아니므로 일반 빌드에서는 실행되지 않는다.
 * 실행: mvn test -Dtest=PopularBooksApiBenchmark (Docker 필요)
 * HTTP API와 Redis 키만 사용하므로 이 파일과 pom.xml을 개선 전 커밋에 복사하면 개선 전 코드도 같은 조건으로 측정할 수 있다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class PopularBooksApiBenchmark {

    private static final int BOOKS = 10_000;
    private static final int VIEWS_PER_DAY = 100_000;
    private static final int ROUNDS = 3;
    private static final Duration WARM_UP = Duration.ofSeconds(1);
    private static final Duration MEASURE = Duration.ofSeconds(3);

    @Container
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Container
    private static final GenericContainer<?> MYSQL = new GenericContainer<>("mysql:8.0")
            .withEnv("MYSQL_ROOT_PASSWORD", "test").withEnv("MYSQL_DATABASE", "bench")
            .withExposedPorts(3306)
            .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*", 1))
            .withStartupTimeout(Duration.ofMinutes(2));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.datasource.url", () -> "jdbc:mysql://%s:%d/bench?allowPublicKeyRetrieval=true&useSSL=false"
                .formatted(MYSQL.getHost(), MYSQL.getMappedPort(3306)));
        registry.add("spring.datasource.driverClassName", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.datasource.username", () -> "root");
        registry.add("spring.datasource.password", () -> "test");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.MySQLDialect");
        // 측정 대상이 아닌 외부 연동의 필수 설정 (컨텍스트 기동용 더미 값)
        registry.add("elasticsearch.host", () -> "localhost");
        registry.add("elasticsearch.port", () -> "9200");
        for (String key : new String[]{"elasticsearch.username", "elasticsearch.password",
                "kakao.api.key", "aladin.ttb-key", "gemini.api-key"}) {
            registry.add(key, () -> "dummy");
        }
    }

    @LocalServerPort private int port;
    @Autowired private BookRepository bookRepository;
    @Autowired private StringRedisTemplate redisTemplate;
    @MockitoBean private ElasticRepository elasticRepository;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @Test
    void measure() throws Exception {
        prepareData();
        assertThat(request()).isEqualTo(200);

        for (int threads : new int[]{1, 50}) {
            List<long[]> rounds = new ArrayList<>();
            for (int round = 1; round <= ROUNDS; round++) {
                run(threads, WARM_UP);
                rounds.add(run(threads, MEASURE));
            }
            System.out.printf(Locale.ROOT, "BENCH|threads=%d|중앙값|rps=%.0f|p50=%.1fms|p95=%.1fms%n", threads,
                    median(rounds, times -> times.length / (double) MEASURE.toSeconds()),
                    median(rounds, times -> percentile(times, 50)),
                    median(rounds, times -> percentile(times, 95)));
        }
    }

    private void prepareData() {
        List<Book> books = bookRepository.saveAll(IntStream.range(0, BOOKS).mapToObj(i -> Book.builder()
                .isbn13(String.valueOf(i)).title("도서" + i).price(1000).content("내용").image("image")
                .publishedDate("2025-01-01").build()).toList());
        long firstId = books.getFirst().getId();
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        Random random = new Random(1);

        for (int day = 0; day < 7; day++) {
            // 인기 도서에 조회가 몰리도록 난수를 제곱해 분포를 치우치게 함 (시드 고정)
            Map<String, Double> views = new HashMap<>();
            for (int i = 0; i < VIEWS_PER_DAY; i++) {
                views.merge(String.valueOf(firstId + (long) (Math.pow(random.nextDouble(), 2) * BOOKS)), 1.0, Double::sum);
            }
            Set<TypedTuple<String>> scores = new HashSet<>();
            views.forEach((bookId, count) -> scores.add(TypedTuple.of(bookId, count)));
            redisTemplate.opsForZSet().add(
                    "daily_ranking:" + today.minusDays(day).format(DateTimeFormatter.BASIC_ISO_DATE), scores);
        }
    }

    private int request() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/books/popular?size=10")).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    /** 각 스레드가 응답을 받는 즉시 다음 요청을 보내고, 요청별 소요 시간(ns)을 정렬해 반환한다. 200이 아니면 실패한다. */
    private long[] run(int threads, Duration duration) throws Exception {
        try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
            long end = System.nanoTime() + duration.toNanos();
            List<Future<List<Long>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    List<Long> times = new ArrayList<>();
                    for (long start = System.nanoTime(); start < end; start = System.nanoTime()) {
                        assertThat(request()).isEqualTo(200);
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

    private static double median(List<long[]> rounds, java.util.function.ToDoubleFunction<long[]> value) {
        return rounds.stream().mapToDouble(value).sorted().toArray()[rounds.size() / 2];
    }

    private static double percentile(long[] sorted, int percentile) {
        return sorted[Math.max(0, (int) Math.ceil(sorted.length * percentile / 100.0) - 1)] / 1_000_000.0;
    }
}
