package com.nhnacademy.book_server.service;

import com.nhnacademy.book_server.config.ClockConfig;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/** 테스트에서 날짜 변경을 재현하기 위한 한국 시간 Clock */
class MutableClock extends Clock {

    private volatile Instant instant;

    MutableClock(String seoulDateTime) {
        set(seoulDateTime);
    }

    void set(String seoulDateTime) {
        this.instant = LocalDateTime.parse(seoulDateTime).atZone(ClockConfig.SERVICE_ZONE).toInstant();
    }

    @Override
    public ZoneId getZone() {
        return ClockConfig.SERVICE_ZONE;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return Clock.fixed(instant, zone);
    }

    @Override
    public Instant instant() {
        return instant;
    }
}
