package com.studyagent.infra.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.*;
import com.studyagent.infra.mq.verla.VerlaEventListener;
import com.studyagent.service.application.verla.quota.VerlaQuotaService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.delegatesTo;

@EnabledIfSystemProperty(named = "rabbitmq.integration", matches = "true")
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "DISPATCH_IT_PORT", matches = "[0-9]+")
class InboxBrokerIT extends InboxFixture {
    private Connection first, second;
    private Channel publisher, active, standby;
    private String queue, dead;

    @BeforeEach
    void connect() throws Exception {
        b = DispatchMysqlIT.start(schema, false, true);
        var factory = new ConnectionFactory();
        factory.setHost("127.0.0.1");
        factory.setPort(Integer.parseInt(System.getProperty("rabbitmq.port")));
        factory.setAutomaticRecoveryEnabled(false);
        first = factory.newConnection();
        second = factory.newConnection();
        publisher = second.createChannel();
        active = first.createChannel();
        standby = second.createChannel();
        dead = publisher.queueDeclare().getQueue();
        queue = shard("s00");
    }

    private String shard(String suffix) throws Exception {
        String name = schema + "." + suffix;
        return publisher.queueDeclare(name, false, false, true, Map.of("x-single-active-consumer", true,
                "x-dead-letter-exchange", "", "x-dead-letter-routing-key", dead)).getQueue();
    }

    @AfterEach
    void disconnect() throws Exception {
        if (first != null) first.abort();
        if (second != null) second.abort();
    }

    private BlockingQueue<Delivery> subscribe(Channel channel, String name) throws Exception {
        var deliveries = new LinkedBlockingQueue<Delivery>();
        channel.basicQos(1);
        channel.basicConsume(name, false, (tag, delivery) -> deliveries.add(delivery), tag -> {});
        return deliveries;
    }

    private void publish(String name, int id) throws Exception {
        var event = prepare(id, "AI_DETECTION_FAILED");
        publisher.basicPublish("", name, null, a.getBean(ObjectMapper.class).writeValueAsBytes(event));
    }

    private Delivery next(BlockingQueue<Delivery> deliveries) throws Exception {
        var d = deliveries.poll(8, TimeUnit.SECONDS);
        assertNotNull(d);
        return d;
    }

    private void consume(AnnotationConfigApplicationContext ctx, Channel channel, Delivery d) throws IOException {
        var properties = new MessageProperties();
        properties.setDeliveryTag(d.getEnvelope().getDeliveryTag());
        ctx.getBean(VerlaEventListener.class).onMessage(new Message(d.getBody(), properties), channel);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptionBeforeOrAfterCommit(boolean committed) throws Exception {
        var one = subscribe(active, queue);
        var two = subscribe(standby, queue);
        publish(queue, 1);
        var delivery = next(one);
        if (!committed) {
            onBeforeCommit(() -> {
                first.abort();
                throw new IllegalStateException("injected rollback");
            });
        }
        Channel interrupted = mock(Channel.class, delegatesTo(active));
        doAnswer(call -> {
            first.abort();
            throw new IOException("injected lost ACK");
        }).when(interrupted).basicAck(anyLong(), anyBoolean());
        assertThrows(AlreadyClosedException.class, () -> consume(a, interrupted, delivery));
        if (committed) {
            check(1, "FAILED");
        } else {
            assertEquals(0, count("verla_event_inbox"));
            assertEquals(0, count("verla_event_cursor"));
            assertEquals(0, count("verla_sse_cursor"));
            assertEquals(0, count("refunds"));
            assertEquals(1, count("verla_dispatch_occupancy"));
            assertEquals(1, count("verla_sessions WHERE status='RUNNING'"));
        }
        var replay = next(two);
        assertTrue(replay.getEnvelope().isRedeliver());
        consume(b, standby, replay);
        publish(queue, 2);
        consume(b, standby, next(two));
        check(1, "FAILED");
        check(2, "FAILED");
        assertEquals(2, count("verla_event_inbox"));
        assertEquals(1, count("verla_sse_cursor WHERE last_seq=2"));
        assertEquals(0, standby.messageCount(dead));
    }

    private void onBeforeCommit(Runnable action) {
        doAnswer(call -> {
            db.update("INSERT INTO refunds VALUES (1,'agent_failed')");
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) { action.run(); }
            });
            return null;
        }).when(a.getBean(VerlaQuotaService.class)).refundBySessionId(1L, "agent_failed");
    }

    @Test
    void openChannelAckFailureStillNacksAndContinues() throws Exception {
        var deliveries = subscribe(active, queue);
        publish(queue, 1);
        Channel brokenAck = mock(Channel.class, delegatesTo(active));
        doThrow(new IOException("injected ACK error")).when(brokenAck).basicAck(anyLong(), anyBoolean());
        var firstDelivery = next(deliveries);
        consume(a, brokenAck, firstDelivery);
        assertTrue(active.isOpen());
        publish(queue, 2);
        consume(a, active, next(deliveries));
        check(1, "FAILED");
        check(2, "FAILED");
        var rejected = publisher.basicGet(dead, true);
        assertNotNull(rejected);
        assertArrayEquals(firstDelivery.getBody(), rejected.getBody());
    }

    @Test
    void twoActiveShardsSerializeConversationDelivery() throws Exception {
        String other = shard("s01");
        var one = subscribe(active, queue);
        var two = subscribe(standby, other);
        publish(queue, 1);
        publish(other, 2);
        var d1 = next(one);
        var d2 = next(two);
        var worker = Executors.newSingleThreadExecutor();
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        onBeforeCommit(() -> {
            locked.countDown();
            try {
                assertTrue(release.await(15, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        try {
            var result = worker.submit(() -> { consume(a, active, d1); return true; });
            assertTrue(locked.await(10, TimeUnit.SECONDS));
            var waiter = CompletableFuture.runAsync(() -> {
                try { awaitLockWait(); } finally { release.countDown(); }
            });
            consume(b, standby, d2);
            waiter.get(10, TimeUnit.SECONDS);
            assertTrue(result.get(10, TimeUnit.SECONDS));
            check(1, "FAILED");
            check(2, "FAILED");
            assertEquals(1, count("verla_sse_cursor WHERE last_seq=2"));
            assertEquals(0, publisher.messageCount(dead));
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    // Force a conflict after the session, turn and occupancy writes, before commit.
    private void lockOtherTurn(AnnotationConfigApplicationContext ctx, int id, int other,
                               CyclicBarrier barrier, BlockingQueue<Integer> errors) {
        var jdbc = ctx.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
        doAnswer(call -> {
            jdbc.update("INSERT INTO refunds VALUES (?,'agent_failed')", id);
            jdbc.execute("SET SESSION innodb_lock_wait_timeout=3");
            if (barrier != null) barrier.await(8, TimeUnit.SECONDS);
            try {
                jdbc.queryForObject("SELECT id FROM verla_turns WHERE id=? FOR UPDATE", Long.class, other);
            } catch (org.springframework.dao.DataAccessException ex) {
                errors.add(((java.sql.SQLException) ex.getMostSpecificCause()).getErrorCode());
                throw ex;
            }
            return null;
        }).when(ctx.getBean(VerlaQuotaService.class)).refundBySessionId((long) id, "agent_failed");
    }

    private void rolledBack(int id) {
        assertEquals(0, count("verla_event_inbox WHERE session_id="+id));
        assertEquals(0, count("verla_event_cursor WHERE session_id="+id));
        assertEquals(0, count("refunds WHERE session_id="+id));
        assertEquals(1, count("verla_dispatch_occupancy WHERE session_id="+id));
        assertEquals(1, count("verla_sessions WHERE id="+id+" AND status='RUNNING'"));
        assertEquals(1, count("verla_turns WHERE id="+id+" AND status='RUNNING_AGENT'"));
    }

    @Test
    void lockTimeoutRollsBackAndDeadLetters() throws Exception {
        var deliveries = subscribe(active, queue);
        publish(queue, 1);
        prepare(2, "AI_DETECTION_FAILED");
        var errors = new LinkedBlockingQueue<Integer>();
        lockOtherTurn(a, 1, 2, null, errors);
        try (var lock = DispatchMysqlIT.source(schema).getConnection(); var stmt = lock.createStatement()) {
            lock.setAutoCommit(false);
            stmt.execute("SELECT id FROM verla_turns WHERE id=2 FOR UPDATE");
            consume(a, active, next(deliveries));
            lock.rollback();
        }
        assertEquals(1205, errors.remove());
        rolledBack(1);
        assertEquals(0, count("verla_sse_cursor"));
        active.basicQos(1); // Wait for the broker to process the NACK on this channel.
        assertEquals(1, publisher.messageCount(dead));
    }

    @Test
    void forcedDeadlockRollsBackOneDeliveryOnly() throws Exception {
        String other = shard("s01");
        var one = subscribe(active, queue);
        var two = subscribe(standby, other);
        publish(queue, 1);
        publish(other, 2);
        var errors = new LinkedBlockingQueue<Integer>();
        var barrier = new CyclicBarrier(2);
        lockOtherTurn(a, 1, 2, barrier, errors);
        lockOtherTurn(b, 2, 1, barrier, errors);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var result = worker.submit(() -> { consume(a, active, next(one)); return true; });
            consume(b, standby, next(two));
            assertTrue(result.get(12, TimeUnit.SECONDS));
        } finally {
            worker.shutdownNow();
        }
        assertEquals(1213, errors.remove());
        assertTrue(errors.isEmpty());
        int winner = db.queryForObject("SELECT session_id FROM refunds", Integer.class);
        check(winner, "FAILED");
        rolledBack(3 - winner);
        assertEquals(1, count("verla_sse_cursor WHERE last_seq=1"));
        var rejected = publisher.basicGet(dead, true);
        assertNotNull(rejected);
        assertEquals(3 - winner, a.getBean(ObjectMapper.class).readTree(rejected.getBody())
                .path("session").path("sessionId").asInt());
    }
}
