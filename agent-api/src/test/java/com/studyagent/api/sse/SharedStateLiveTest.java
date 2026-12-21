package com.studyagent.api.sse;

import com.studyagent.api.config.VerlaSseProperties;
import com.studyagent.service.application.NotifyApplicationService;
import com.studyagent.service.application.VerlaSharedState;
import com.studyagent.service.application.request.NotifyDispatchRequest;
import com.studyagent.service.config.NotifyConfig;
import com.studyagent.service.domain.notify.NotifySendResult;
import com.studyagent.service.domain.notify.NotifySender;
import com.studyagent.service.application.TaskApplicationService;
import com.studyagent.service.application.request.SaveDraftRequest;
import com.studyagent.service.config.TaskSubmitConfig;
import com.studyagent.service.domain.task.Task;
import com.studyagent.service.domain.task.TaskId;
import com.studyagent.service.domain.task.TaskRepository;
import com.studyagent.service.domain.task.TaskStatus;
import com.studyagent.service.domain.user.ClerkClient;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;

import static org.mockito.Mockito.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfSystemProperty(named = "verla.redis.live.enabled", matches = "true")
class SharedStateLiveTest {
    private final String namespace = UUID.randomUUID().toString();
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;

    @BeforeEach
    void connect() {
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.getInteger("verla.redis.live.port", 6379));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
    }

    @AfterEach
    void disconnect() {
        factory.destroy();
    }

    @Test
    void expiredOwnerCannotReleaseOrFinishAnotherClaim() {
        var a = new VerlaSharedState(redis, namespace);
        var b = new VerlaSharedState(redis, namespace);
        Duration ttl = Duration.ofSeconds(30);
        String old = a.claim("draft:1", ttl);
        assertThat(b.claim("draft:1", ttl)).isNull();
        a.release("draft:1", old);
        String current = b.claim("draft:1", ttl);
        a.release("draft:1", old);
        assertThat(a.finish("draft:1", old, "12")).isFalse();
        assertThat(b.finish("draft:1", current, "13")).isTrue();
        assertThat(a.read("draft:1")).isEqualTo("13");
        assertThat(redis.getExpire("verla:" + namespace + ":draft:1")).isBetween(1L, 30L);
        assertThat(a.countThisMinute("ops")).isOne();
        assertThat(redis.getExpire("verla:" + namespace + ":minute:ops")).isBetween(0L, 60L);
    }

    @Test
    void retryableFailureAllowsRetryAndSuccessDeduplicatesAcrossInstancesPerTarget() {
        var config = new NotifyConfig();
        config.setEnabled(true);
        config.setApiToken("test");
        var sends = new AtomicInteger();
        NotifySender sender = message -> NotifySendResult.builder()
                .success(sends.incrementAndGet() > 1).retryable(true).build();
        var a = new NotifyApplicationService(config, sender, new VerlaSharedState(redis, namespace));
        var b = new NotifyApplicationService(config, sender, new VerlaSharedState(redis, namespace));
        var request = NotifyDispatchRequest.builder().sourceService("springboot_backend").eventId("same")
                .scene("task.failed").target("default").title("test").content("test").env("test").build();
        assertThat(a.dispatch(request, "test").getCode()).isEqualTo(5000);
        assertThat(b.dispatch(request, "test").getCode()).isZero();
        assertThat(a.dispatch(request, "test").getCode()).isEqualTo(4003);
        request.setTarget("another");
        assertThat(a.dispatch(request, "test").getCode()).isZero();
        assertThat(sends.get()).isEqualTo(3);
    }

    @Test
    void draftRollbackReleasesClaimAndCommitMakesIdVisible() {
        var tasks = mock(TaskRepository.class);
        var user = new ClerkClient.UserInfo();
        user.clerkUserId = "user";
        var clerk = mock(ClerkClient.class);
        when(clerk.verifyToken("token")).thenReturn(user);
        var draft = Task.builder().id(TaskId.of(42L)).clerkUserId("user").status(TaskStatus.DRAFT).build();
        when(tasks.save(any())).thenReturn(draft);
        when(tasks.findById(any())).thenReturn(Optional.of(draft));
        var a = drafts(tasks, clerk);
        var b = drafts(tasks, clerk);
        var request = SaveDraftRequest.builder().token("token").taskTitle("title").build();
        for (int status : new int[]{TransactionSynchronization.STATUS_ROLLED_BACK, TransactionSynchronization.STATUS_COMMITTED}) {
            TransactionSynchronizationManager.initSynchronization();
            try {
                assertThat(a.saveDraft(request).deduplicated()).isFalse();
                TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCompletion(status));
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }
        var result = b.saveDraft(request);
        assertThat(result.draftId()).isEqualTo(42L);
        assertThat(result.deduplicated()).isTrue();
        verify(tasks, times(2)).save(any());
    }

    private TaskApplicationService drafts(TaskRepository tasks, ClerkClient clerk) {
        return new TaskApplicationService(tasks, null, null, null, clerk, null, null, null, null, null,
                new TaskSubmitConfig(), null, new VerlaSharedState(redis, namespace));
    }

    @Test
    void bothLimitsAreSharedAndExpiredLeaseCannotBeRevived() {
        var props = new VerlaSseProperties();
        props.setMaxEmittersPerConversation(1);
        props.setMaxEmittersPerUser(1);
        var a = new VerlaSseLeases(redis, props, namespace);
        var b = new VerlaSseLeases(redis, props, namespace);
        String id = a.open("alice", 1L);
        assertThat(b.open("alice", 2L)).isNull();
        assertThat(b.open("bob", 1L)).isNull();
        assertThat(a.renew("alice", 1L, id)).isTrue();
        redis.opsForZSet().add("verla:" + namespace + ":{sse}:user:alice", id, 0);
        assertThat(a.renew("alice", 1L, id)).isFalse();
        String replacement = b.open("alice", 2L);
        assertThat(replacement).isNotNull();
        a.close("alice", 1L, id);
        a.close("alice", 1L, id);
        assertThat(b.renew("alice", 2L, replacement)).isTrue();
        b.close("alice", 2L, replacement);
    }
}
