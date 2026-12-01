package org.dataone.notifications.event.consumer;

import com.rabbitmq.client.Channel;
import org.apache.commons.configuration2.Configuration;
import org.dataone.notifications.NsConfig;
import org.dataone.notifications.event.NsEventMessage;
import org.dataone.notifications.event.NsEventMessage.NsEvent;
import org.dataone.notifications.event.RabbitMqConnection;
import org.dataone.notifications.event.RabbitMqProperties;
import org.dataone.notifications.event.notifier.NotificationListener;
import org.dataone.notifications.event.notifier.NotificationDeferredException;
import org.dataone.notifications.resource.SubscriptionResourceType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.ObjectMapper;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

@Testcontainers
class RabbitMqConsumerIT {

    private static final String QUEUE_NAME = "consumer-test-queue";
    private static final BlockingQueue<NsEvent> receivedEvents = new LinkedBlockingQueue<>();

    @Container
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:latest");

    @Mock
    private Configuration mockConfig;

    @Test
    void consumesEventMessageFromQueue() throws Exception {
        receivedEvents.clear();
        RabbitMqProperties props =
            new RabbitMqProperties(
                rabbit.getHost(),
                rabbit.getAmqpPort(),
                rabbit.getAdminUsername(),
                rabbit.getAdminPassword(),
                "/",
                QUEUE_NAME,
                10,
                "",
                QUEUE_NAME);
        RabbitMqConnection connection = new RabbitMqConnection(props);

        RabbitMqConsumer consumer;

        NsEventProcessor processor = new NsEventProcessor(mockConfig);
        consumer = new RabbitMqConsumer(QUEUE_NAME, processor, connection);

        NsEvent event = new NsEvent(
            "subscriber-1", "subscribed-pid", "new-pid",
                                    SubscriptionResourceType.datasetChanges);
        byte[] body = new ObjectMapper().writeValueAsBytes(new NsEventMessage(event));

        try {
            try (Channel publisher = connection.newChannel()) {
                publisher.confirmSelect();
                publisher.basicPublish("", QUEUE_NAME, null, body);
                publisher.waitForConfirmsOrDie(10_000);
            }

            consumer.start();

            assertEquals(
                event, receivedEvents.poll(10, TimeUnit.SECONDS),
                "the listener should receive the published event");
        } finally {
            consumer.close();
            connection.close();
        }
    }

    @Test
    void deferralRequeuesPrefetchedMessagesAndResumesWithoutHotLoop() throws Exception {
        String queue = "consumer-deferral-test";
        RabbitMqProperties props = new RabbitMqProperties(
            rabbit.getHost(), rabbit.getAmqpPort(), rabbit.getAdminUsername(),
            rabbit.getAdminPassword(), "/", queue, 10, "", QUEUE_NAME);
        RabbitMqConnection connection = new RabbitMqConnection(props);
        NsEventProcessor processor = mock(NsEventProcessor.class);
        RabbitMqConsumer consumer = new RabbitMqConsumer(queue, processor, connection);
        CountDownLatch firstDelivery = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        BlockingQueue<String> processed = new LinkedBlockingQueue<>();
        doAnswer(invocation -> {
            String body = invocation.getArgument(0);
            if (attempts.getAndIncrement() == 0) {
                firstDelivery.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release delivery");
                }
                throw new NotificationDeferredException("retry", Instant.now().plusSeconds(2));
            }
            processed.add(body);
            return null;
        }).when(processor).process(anyString());

        try (Channel publisher = connection.newChannel()) {
            for (int i = 0; i < 5; i++) {
                publisher.basicPublish("", queue, null, ("message-" + i).getBytes(StandardCharsets.UTF_8));
            }
            consumer.start();
            assertTrue(firstDelivery.await(10, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (publisher.queueDeclarePassive(queue).getMessageCount() != 0
                && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            assertEquals(0, publisher.queueDeclarePassive(queue).getMessageCount());
            release.countDown();
            Thread.sleep(500);
            assertEquals(1, attempts.get(), "consumer should remain paused");

            var received = new HashSet<String>();
            for (int i = 0; i < 5; i++) {
                String body = processed.poll(10, TimeUnit.SECONDS);
                assertNotNull(body, "all prefetched messages should be redelivered");
                received.add(body);
            }
            assertEquals(5, received.size());
            assertEquals(6, attempts.get());
        } finally {
            release.countDown();
            consumer.close();
            connection.close();
        }
    }

    @BeforeEach
    public void initMocks() {
        mockConfig = org.mockito.Mockito.mock(Configuration.class);
        when(mockConfig.getKeys("ns.messaging.notifiers")).thenReturn(
            List.of("ns.messaging.notifiers.RecordingListener").iterator());
        when(mockConfig.getString("ns.messaging.notifiers.RecordingListener.className")).thenReturn(
            RecordingListener.class.getName());
        try (MockedStatic<NsConfig> nsConfig = mockStatic(NsConfig.class)) {
            nsConfig.when(NsConfig::getConfig).thenReturn(mockConfig);
        }
    }

    public static class RecordingListener implements NotificationListener {
        @Override
        public String handleNotification(NsEvent event) {
            receivedEvents.add(event);
            return event.subscriberId();
        }
    }
}
