package com.nhnacademy.book_server.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.ZoneId;

@Configuration
public class ClockConfig {

    public static final ZoneId SERVICE_ZONE = ZoneId.of("Asia/Seoul");

    // 서버(JVM) 타임존과 무관하게 한국 시간 기준으로 날짜를 계산하기 위한 Clock
    @Bean
    public Clock clock() {
        return Clock.system(SERVICE_ZONE);
    }
}
