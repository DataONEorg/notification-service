package org.dataone.notifications.event.consumer;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.CancelCallback;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.DeliverCallback;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.Envelope;
import org.dataone.notifications.event.RabbitMqConnection;
import org.dataone.notifications.event.notifier.NotificationDeferredException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RabbitMqConsumerTest {

    private static final String QUEUE_NAME = "notifications";
    private static final long DELIVERY_TAG = 42L;

    @Mock
    private RabbitMqConnection connection;

    @Mock
    private Channel channel;

    @Mock
    private NsEventProcessor processor;

    private RabbitMqConsumer consumer;

    private static Delivery delivery() {
        return new Delivery(
            new Envelope(DELIVERY_TAG, false, "", QUEUE_NAME), new AMQP.BasicProperties(),
            new byte[0]);
    }

    @BeforeEach
    void setUp() {
        consumer = new RabbitMqConsumer(QUEUE_NAME, processor, connection);
    }

    @Test
    void startRegistersConsumerAndAcknowledgesProcessedMessage() throws Exception {
        when(connection.newChannel()).thenReturn(channel);
        consumer.start();

        ArgumentCaptor<DeliverCallback> callback = ArgumentCaptor.forClass(DeliverCallback.class);
        verify(channel).basicConsume(
            eq(QUEUE_NAME), eq(false), callback.capture(), any(CancelCallback.class));

        Delivery delivery = delivery();
        callback.getValue().handle("consumer-tag", delivery);

        verify(processor).process(new String(delivery.getBody()));
        verify(channel).basicAck(DELIVERY_TAG, false);
    }

    @Test
    void startAcknowledgesMessageWhenProcessingFails() throws Exception {
        when(connection.newChannel()).thenReturn(channel);
        doThrow(new IllegalStateException("processing failed")).when(processor)
            .process(any(String.class));
        consumer.start();

        ArgumentCaptor<DeliverCallback> callback = ArgumentCaptor.forClass(DeliverCallback.class);
        verify(channel).basicConsume(
            eq(QUEUE_NAME), eq(false), callback.capture(), any(CancelCallback.class));

        Delivery delivery = delivery();
        callback.getValue().handle("consumer-tag", delivery);

        verify(processor).process(new String(delivery.getBody()));
        verify(channel).basicAck(DELIVERY_TAG, false);
    }

    @Test
    void deferralClosesChannelAndResumesWithoutAcknowledging() throws Exception {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        Channel resumedChannel = mock(Channel.class);
        consumer = new RabbitMqConsumer(QUEUE_NAME, processor, connection, scheduler);
        when(connection.newChannel()).thenReturn(channel, resumedChannel);
        doThrow(new NotificationDeferredException("daily limit", Instant.now().plusSeconds(60)))
            .when(processor).process(any(String.class));
        consumer.start();
        ArgumentCaptor<DeliverCallback> deliveryCallback = ArgumentCaptor.forClass(DeliverCallback.class);
        verify(channel).basicConsume(
            eq(QUEUE_NAME), eq(false), deliveryCallback.capture(), any(CancelCallback.class));

        deliveryCallback.getValue().handle("consumer-tag", delivery());
        verify(channel).close();
        verify(channel, never()).basicAck(DELIVERY_TAG, false);
        deliveryCallback.getValue().handle("consumer-tag", delivery());
        verify(processor).process(any(String.class));

        ArgumentCaptor<Runnable> resume = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(resume.capture(), org.mockito.ArgumentMatchers.anyLong(),
            eq(TimeUnit.MILLISECONDS));
        resume.getValue().run();
        verify(resumedChannel).basicConsume(
            eq(QUEUE_NAME), eq(false), any(DeliverCallback.class), any(CancelCallback.class));
        consumer.stop();
        verify(scheduler).shutdownNow();
    }

    @Test
    void resumeRetriesAfterConnectionFailureAndStopCancelsRetry() throws Exception {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        consumer = new RabbitMqConsumer(QUEUE_NAME, processor, connection, scheduler);
        when(connection.newChannel()).thenReturn(channel).thenThrow(new IOException("unavailable"));
        doThrow(new NotificationDeferredException("daily limit", Instant.now().plusSeconds(60)))
            .when(processor).process(any(String.class));
        consumer.start();
        ArgumentCaptor<DeliverCallback> deliveryCallback = ArgumentCaptor.forClass(DeliverCallback.class);
        verify(channel).basicConsume(
            eq(QUEUE_NAME), eq(false), deliveryCallback.capture(), any(CancelCallback.class));
        deliveryCallback.getValue().handle("consumer-tag", delivery());
        ArgumentCaptor<Runnable> tasks = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(tasks.capture(), org.mockito.ArgumentMatchers.anyLong(),
            eq(TimeUnit.MILLISECONDS));
        tasks.getValue().run();
        verify(scheduler).schedule(any(Runnable.class), eq(5000L), eq(TimeUnit.MILLISECONDS));
        consumer.stop();
        verify(scheduler).shutdownNow();
        tasks.getValue().run();
        verify(connection, org.mockito.Mockito.times(2)).newChannel();
    }

    @Test
    void deferralClosesConnectionIfChannelCloseFails() throws Exception {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        consumer = new RabbitMqConsumer(QUEUE_NAME, processor, connection, scheduler);
        when(connection.newChannel()).thenReturn(channel);
        doThrow(new IOException("close failed")).when(channel).close();
        doThrow(new NotificationDeferredException("daily limit", Instant.now().plusSeconds(60)))
            .when(processor).process(any(String.class));
        consumer.start();
        ArgumentCaptor<DeliverCallback> callback = ArgumentCaptor.forClass(DeliverCallback.class);
        verify(channel).basicConsume(
            eq(QUEUE_NAME), eq(false), callback.capture(), any(CancelCallback.class));
        callback.getValue().handle("consumer-tag", delivery());
        verify(connection).close();
        verify(channel, never()).basicAck(DELIVERY_TAG, false);
        verify(scheduler).schedule(any(Runnable.class), org.mockito.ArgumentMatchers.anyLong(),
            eq(TimeUnit.MILLISECONDS));
        consumer.stop();
    }

    @Test
    void resumeStopsIfFailedRegistrationCannotBeCleanedUp() throws Exception {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        Channel resumedChannel = mock(Channel.class);
        consumer = new RabbitMqConsumer(QUEUE_NAME, processor, connection, scheduler);
        when(connection.newChannel()).thenReturn(channel, resumedChannel);
        doThrow(new IOException("registration failed")).when(resumedChannel).basicConsume(
            eq(QUEUE_NAME), eq(false), any(DeliverCallback.class), any(CancelCallback.class));
        doThrow(new IOException("channel close failed")).when(resumedChannel).close();
        doThrow(new IOException("connection close failed")).when(connection).close();
        doThrow(new NotificationDeferredException("daily limit", Instant.now().plusSeconds(60)))
            .when(processor).process(any(String.class));
        consumer.start();
        ArgumentCaptor<DeliverCallback> callback = ArgumentCaptor.forClass(DeliverCallback.class);
        verify(channel).basicConsume(
            eq(QUEUE_NAME), eq(false), callback.capture(), any(CancelCallback.class));
        callback.getValue().handle("consumer-tag", delivery());
        ArgumentCaptor<Runnable> resume = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(resume.capture(), org.mockito.ArgumentMatchers.anyLong(),
            eq(TimeUnit.MILLISECONDS));
        resume.getValue().run();
        verify(connection).stopHealthProbe();
        verify(scheduler).shutdownNow();
        verify(scheduler, never()).schedule(any(Runnable.class), eq(5000L), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void startDoesNotRegisterAnotherConsumerWhenAlreadyRunning() throws Exception {
        when(connection.newChannel()).thenReturn(channel);

        consumer.start();
        consumer.start();

        verify(connection).newChannel();
        verify(channel).basicConsume(
            eq(QUEUE_NAME), eq(false), any(DeliverCallback.class), any(CancelCallback.class));
        verifyNoMoreInteractions(connection, channel);
    }

    @Test
    void stopClosesChannelAndConnection() throws Exception {
        when(connection.newChannel()).thenReturn(channel);
        consumer.start();

        consumer.stop();
        consumer.stop();

        verify(channel).close();
        verify(connection).close();
        verify(connection).newChannel();
    }

    @Test
    void startFailureClosesConnectionAndReportsFailure() throws Exception {
        IOException cause = new IOException("broker unavailable");
        when(connection.newChannel()).thenThrow(cause);

        IllegalStateException error =
            assertThrows(IllegalStateException.class, () -> consumer.start());

        assertEquals("Failed to start consumer", error.getMessage());
        assertEquals(cause, error.getCause());
        verify(connection).close();
    }

    @Test
    void startFailureWhenQueueNameNullOrBlank() {
        IllegalStateException error = assertThrows(
            IllegalStateException.class, () -> new RabbitMqConsumer(null, processor, connection));
        assertEquals(
            "RabbitMqConsumer connection {connection}, processor {processor}, or queue name "
                + "{null} invalid", error.getMessage());

        IllegalStateException error2 = assertThrows(
            IllegalStateException.class, () -> new RabbitMqConsumer(" ", processor, connection));
        assertEquals(
            "RabbitMqConsumer connection {connection}, processor {processor}, or queue name "
                + "{ } invalid", error2.getMessage());
    }

    @Test
    void startFailureWhenProcessorNull() {
        IllegalStateException error = assertThrows(
            IllegalStateException.class, () -> new RabbitMqConsumer(QUEUE_NAME, null, connection));
        assertEquals(
            "RabbitMqConsumer connection {connection}, processor {null}, or queue name "
                + "{notifications} invalid", error.getMessage());
    }

    @Test
    void startFailureWhenConnectionNull() {
        IllegalStateException error = assertThrows(
            IllegalStateException.class, () -> new RabbitMqConsumer(QUEUE_NAME, processor, null));
        assertEquals(
            "RabbitMqConsumer connection {null}, processor {processor}, or queue name "
                + "{notifications} invalid", error.getMessage());
    }
}
