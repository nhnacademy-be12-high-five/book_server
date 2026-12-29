package com.nhnacademy.book_server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nhnacademy.book_server.config.CacheConfig;
import com.nhnacademy.book_server.config.ClockConfig;
import com.nhnacademy.book_server.controller.UserBookController;
import com.nhnacademy.book_server.entity.Book;
import com.nhnacademy.book_server.exception.GlobalExceptionHandler;
import com.nhnacademy.book_server.feign.OrderFeignClient;
import com.nhnacademy.book_server.repository.BookRepository;
import com.nhnacademy.book_server.service.search.ElasticService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 일회용 Redis를 실제로 멈추거나 중단해 도서 상세 API가 정상 응답하는지 검증하는 통합 테스트 (mvn verify, Docker 필요).
 * 중단한 Redis는 같은 포트로 되살릴 수 없으므로 중단 테스트를 마지막에 실행한다.
 */
@DataJpaTest
@ImportAutoConfiguration(RedisAutoConfiguration.class)
@Import({UserBookController.class, GlobalExceptionHandler.class, BookService.class, BookRankingService.class,
        CacheConfig.class, ClockConfig.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BookDetailRedisOutageIT {

    @Container
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.timeout", () -> "500ms"); // 미설정 시 Lettuce 기본값 60초
    }

    @Autowired private UserBookController userBookController;
    @Autowired private GlobalExceptionHandler exceptionHandler;
    @Autowired private BookRankingService bookRankingService;
    @Autowired private BookRepository bookRepository;

    @MockitoBean private ObjectMapper objectMapper;
    @MockitoBean private ElasticService elasticService;
    @MockitoBean private OrderFeignClient orderFeignClient;

    private MockMvc mockMvc;
    private Long bookId;

    @BeforeEach
    void setUp() throws Exception {
        mockMvc = MockMvcBuilders.standaloneSetup(userBookController).setControllerAdvice(exceptionHandler).build();
        bookRepository.deleteAll();
        bookId = bookRepository.save(Book.builder().isbn13("9791112223334").title("장애 테스트 도서")
                .price(1000).content("").publishedDate("2026-01-01").build()).getId();

        // Redis가 정상일 때의 조회와 집계
        assertBookDetailIsOk(1L);
        assertThat(bookRankingService.recordView(bookId, 1L)).as("이미 집계된 조회").isFalse();
    }

    @Test
    @Order(1)
    @DisplayName("Redis가 응답하지 않아도 상세 조회는 200, 복구되면 다시 집계")
    void redisHangs() throws Exception {
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertRedisIsUnavailable();
            assertBookDetailIsOk(2L);
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }

        assertThat(bookRankingService.recordView(bookId, 3L)).isTrue();
    }

    @Test
    @Order(2)
    @DisplayName("Redis가 중단되어도 상세 조회는 DB에서 읽어 200")
    void redisStops() throws Exception {
        REDIS.stop();

        assertRedisIsUnavailable();
        assertBookDetailIsOk(2L);
    }

    private void assertBookDetailIsOk(Long memberId) throws Exception {
        mockMvc.perform(get("/api/books/{id}", bookId).header("X-USER-ID", memberId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("장애 테스트 도서"));
    }

    // 장애가 실제로 발생한 상태에서 검증하고 있는지 확인
    private void assertRedisIsUnavailable() {
        assertThatThrownBy(() -> bookRankingService.recordView(bookId, 999L)).isInstanceOf(DataAccessException.class);
    }
}
