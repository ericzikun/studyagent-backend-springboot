package com.studyagent.infra.repository.user;

import com.studyagent.infra.converter.UserConverter;
import com.studyagent.infra.entity.UserProfileEntity;
import com.studyagent.infra.mapper.UserMapper;
import com.studyagent.service.domain.user.User;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserProfileCreatedAtTest {
    @Test
    void profileUpdateKeepsTheOriginalRegistrationTime() {
        var mapper = mock(UserMapper.class);
        var repository = new UserRepositoryImpl(mapper, new UserConverter());
        var registeredAt = LocalDateTime.of(2026, 12, 1, 10, 0);
        var existing = new UserProfileEntity();
        existing.setClerkUserId("user_test");
        existing.setCreatedAt(registeredAt);
        when(mapper.selectOne(any())).thenReturn(existing);

        repository.save(User.builder()
                .clerkUserId("user_test")
                .createdAt(registeredAt.plusHours(24))
                .build());

        var capture = ArgumentCaptor.forClass(UserProfileEntity.class);
        verify(mapper).updateById(capture.capture());
        assertThat(capture.getValue().getCreatedAt()).isEqualTo(registeredAt);
    }
}
