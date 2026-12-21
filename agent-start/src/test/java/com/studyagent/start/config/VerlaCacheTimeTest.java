package com.studyagent.start.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.studyagent.service.application.verla.cache.TurnMetaCacheValue;
import com.studyagent.service.application.verla.cache.VerlaCacheJsonCodec;
import com.studyagent.service.domain.verla.VerlaTurn;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VerlaCacheTimeTest {
    @Test
    void cacheRoundTripsLocalTimeWithApplicationMapper() {
        var mapper = new JacksonConfig().objectMapper(new Jackson2ObjectMapperBuilder());
        var codec = new VerlaCacheJsonCodec(mapper);
        var time = LocalDateTime.of(2026, 12, 18, 13, 20, 45, 123000000);
        var turn = VerlaTurn.builder().id(1L).createdAt(time).build();
        String json = codec.encode(1L, new TurnMetaCacheValue(turn));
        var type = new TypeReference<VerlaCacheJsonCodec.CacheEnvelope<TurnMetaCacheValue>>() {};
        assertEquals(time, codec.decode(json, type).getData().turn().getCreatedAt());
        String legacy = json.replace(time + "+08:00", time.toString());
        assertEquals(time, codec.decode(legacy, type).getData().turn().getCreatedAt());
    }
}
