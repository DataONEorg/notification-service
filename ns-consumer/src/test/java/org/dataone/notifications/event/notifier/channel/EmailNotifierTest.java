package org.dataone.notifications.event.notifier.channel;

import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.apache.commons.configuration2.Configuration;
import org.dataone.notifications.NsConfig;
import org.dataone.notifications.event.NsEventMessage.NsEvent;
import org.dataone.notifications.event.notifier.NotificationDeferredException;
import org.dataone.notifications.exception.NotificationDeliveryException;
import org.dataone.notifications.resource.SubscriptionResourceType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.org.webcompere.systemstubs.environment.EnvironmentVariables;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EmailNotifierTest {

    private static final String ORCID = "https://orcid.org/0000-0001-2345-6789";
    private static final String EMAIL = "person@example.org";
    private static final String FROM_ADDRESS = "no-reply@test.dataone.org";
    private static final String FROM_NAME = "DataONE Test Notifications";
    private static final String SUBJECT = "DataONE Test Notification for {resourceType}";
    private static final String ACCOUNT_SERVICE_URL = "https://accounts.example.org/subjects";

    @Mock
    private HttpClient client;
    @Mock
    private HttpResponse<String> response;
    @Mock
    private Configuration config;

    private EmailNotifier notifier;

    private static NsEvent event() {
        return event(SubscriptionResourceType.datasetChanges);
    }

    private static NsEvent event(SubscriptionResourceType resourceType) {
        return new NsEvent(
            ORCID, "subscribed-pid", "new-pid",
            resourceType);
    }

    private static String subjectInfo(String subject) {
        return "<subjectInfo><person><subject>" + subject + "</subject><email>" + EMAIL
            + "</email></person></subjectInfo>";
    }

    @BeforeEach
    void setUp() throws Exception {
        lenient()
            .when(config.getInt("ns.messaging.notifiers.email.accountSvc.connectTimeoutSec", 10))
            .thenReturn(10);
        when(config.getString("ns.messaging.notifiers.email.host")).thenReturn("smtp.example.org");
        when(config.getString("ns.messaging.notifiers.email.dailyLimit", "")).thenReturn("");
        when(config.getString("ns.messaging.notifiers.email.port", "1025")).thenReturn("1025");
        when(config.getString("ns.messaging.notifiers.email.accountSvc.url")).thenReturn(
            ACCOUNT_SERVICE_URL);
        when(config.getString("ns.messaging.notifiers.email.fromAddress")).thenReturn(FROM_ADDRESS);
        when(config.getString("ns.messaging.notifiers.email.fromName")).thenReturn(FROM_NAME);
        when(config.getString(
            "ns.messaging.notifiers.email.templates.datasetChanges.subject")).thenReturn(SUBJECT);
        when(config.getString(
            "ns.messaging.notifiers.email.templates.datasetChanges.body")).thenReturn(
                "You subscribed to notifications for action: {resourceType} on the resource "
                    + "with identifier: {subscribedPid}. A new version is available at: "
                    + "https://example.org/view/{newPid}");
        when(config.getString(
            "ns.messaging.notifiers.email.templates.portalMetaChanges.subject")).thenReturn(SUBJECT);
        when(config.getString(
            "ns.messaging.notifiers.email.templates.portalMetaChanges.body")).thenReturn(
                "You subscribed to notifications for action: {resourceType} on the resource "
                    + "with identifier: {subscribedPid}. A new version is available at: "
                    + "https://example.org/view/{newPid}");
        when(config.getString(
            "ns.messaging.notifiers.email.templates.testNoType.subject")).thenReturn(SUBJECT);
        when(config.getString(
            "ns.messaging.notifiers.email.templates.testType.body")).thenReturn(
                "You subscribed to notifications for action: {resourceType} on the resource "
                    + "with identifier: {subscribedPid}. A new version is available at: "
                    + "https://example.org/view/{newPid}");
        when(config.getString(
            "ns.messaging.notifiers.email.templates.testType.subject")).thenReturn(SUBJECT);
        when(config.getString(
            "ns.messaging.notifiers.email.templates.testNoType.body")).thenReturn(
                "You subscribed to notifications for action: {resourceType} on the resource "
                    + "with identifier: {subscribedPid}. A new version is available at: "
                    + "https://example.org/view/{newPid}");
        EnvironmentVariables env = new EnvironmentVariables(
            "ACCOUNT_SERVICE_BEARER_TOKEN", "myJwtToken", "EMAIL_USERNAME", "testUser",
            "EMAIL_PASSWORD", "testPassword");
        env.setup();
        try (MockedStatic<NsConfig> nsConfig = mockStatic(NsConfig.class)) {
            nsConfig.when(NsConfig::getConfig).thenReturn(config);
            notifier = new EmailNotifier(client);
        }
    }

    @ParameterizedTest
    @CsvSource({"' http://orcid.org/0000-0123-4567-890X ', orcid.org/0000-0123-4567-890X",
        "' https://orcid.org/0000-0123-4567-890X ', orcid.org/0000-0123-4567-890X",
        "' orcid.org/0000-0123-4567-890X ', orcid.org/0000-0123-4567-890X",
        "'ftp://orcid.org/0000-0123-4567-890X', ftp://orcid.org/0000-0123-4567-890X",
        "'HTTP://orcid.org/0000-0123-4567-890X', HTTP://orcid.org/0000-0123-4567-890X"})
    void stripSchemeRemovesOnlyLeadingHttpSchemes(String subject, String expected) {
        assertEquals(expected, EmailNotifier.stripScheme(subject));
    }

    @Test
    void extractEmailFindsMatchingPersonAndTrimsFirstEmail() throws Exception {
        String xml = """
                     <subjectInfo>
                       <person><email>no-subject@example.org</email></person>
                       <person><subject>https://orcid.org/other</subject><email>other@example.org</email></person>
                       <person><subject> http://orcid.org/0000-0001-2345-6789 </subject>
                         <email> person@example.org </email><email>second@example.org</email>
                       </person>
                     </subjectInfo>
                     """;

        assertEquals(EMAIL, EmailNotifier.extractEmail(xml, " " + ORCID + " "));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<email>   </email>"})
    void extractEmailRejectsMissingOrBlankEmail(String emailElement) {
        String xml = "<subjectInfo><person><subject>" + ORCID + "</subject>" + emailElement
            + "</person></subjectInfo>";

        IOException error =
            assertThrows(IOException.class, () -> EmailNotifier.extractEmail(xml, ORCID));
        assertTrue(error.getMessage().contains("No email found for " + ORCID));
    }

    @Test
    void extractEmailRejectsUnmatchedPerson() {
        String xml =
            "<subjectInfo><person><subject>" + ORCID + "-different</subject><email>" + EMAIL
                + "</email></person></subjectInfo>";

        IOException error =
            assertThrows(IOException.class, () -> EmailNotifier.extractEmail(xml, ORCID));
        assertTrue(error.getMessage().contains("No person matching " + ORCID));
    }

    @ParameterizedTest
    @ValueSource(strings = {"<subjectInfo>",
        "<!DOCTYPE subjectInfo [<!ENTITY xxe SYSTEM 'file:///etc/passwd'>]>"
            + "<subjectInfo>&xxe;</subjectInfo>"})
    void extractEmailRejectsMalformedXmlAndDoctype(String xml) {
        IOException error =
            assertThrows(IOException.class, () -> EmailNotifier.extractEmail(xml, ORCID));
        assertTrue(error.getMessage().contains("Unable to parse Account Service response"));
        assertInstanceOf(org.xml.sax.SAXException.class, error.getCause());
    }

    @Test
    void getEmailForOrcidEncodesSubscriberAndReturnsAddress() throws Exception {
        String subscriber = ORCID + " a+b";
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(
            response);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(subjectInfo(subscriber));

        assertEquals(EMAIL, notifier.getEmailForOrcid(subscriber).getAddress());

        ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(client).send(request.capture(), any(HttpResponse.BodyHandler.class));
        assertEquals(
            URI.create(
                ACCOUNT_SERVICE_URL + "/https%3A%2F%2Forcid.org%2F0000-0001-2345-6789%20a%2Bb"),
            request.getValue().uri());
        assertEquals("GET", request.getValue().method());
        assertEquals(
            "application/xml", request.getValue().headers().firstValue("Accept").orElseThrow());
        assertTrue(request.getValue().timeout().isPresent());
    }

    @Test
    void getEmailForOrcidRejectsUnsuccessfulResponse() throws Exception {
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(
            response);
        when(response.statusCode()).thenReturn(503);
        when(response.body()).thenReturn("unavailable");

        IOException error = assertThrows(IOException.class, () -> notifier.getEmailForOrcid(ORCID));
        assertTrue(error.getMessage().contains("HTTP 503: unavailable"));
    }

    @Test
    void getEmailForOrcidPropagatesIoFailure() throws Exception {
        IOException cause = new IOException("connection failed");
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenThrow(
            cause);

        assertSame(cause, assertThrows(IOException.class, () -> notifier.getEmailForOrcid(ORCID)));
    }

    @ParameterizedTest
    @CsvSource({
        "datasetChanges, 'DataONE Test Notification for datasetChanges', 'action: datasetChanges'",
        "testType, 'DataONE Test Notification for testType', 'action: testType'",
        "testNoType, 'DataONE Test Notification for testNoType', 'action: testNoType'"
    })
    void handleNotificationSelectsAndRendersTemplate(
        SubscriptionResourceType resourceType,
        String expectedSubject,
        String expectedBody) throws Exception {
        EmailNotifier spy = spy(notifier);
        doReturn(new InternetAddress(EMAIL)).when(spy).getEmailForOrcid(ORCID);

        try (MockedStatic<Transport> transport = mockStatic(Transport.class)) {
            spy.handleNotification(event(resourceType));

            ArgumentCaptor<Message> message = ArgumentCaptor.forClass(Message.class);
            transport.verify(() -> Transport.send(message.capture()));
            MimeMessage sent = (MimeMessage) message.getValue();
            assertEquals(expectedSubject, sent.getSubject());
            String body = sent.getContent().toString();
            assertTrue(body.contains(expectedBody));
            assertTrue(body.contains("new-pid"));
        }
    }

    @Test
    void getEmailForOrcidRestoresInterruptedStatus() throws Exception {
        InterruptedException cause = new InterruptedException("interrupted");
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenThrow(
            cause);

        try {
            IOException error =
                assertThrows(IOException.class, () -> notifier.getEmailForOrcid(ORCID));
            assertSame(cause, error.getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void handleNotificationSendsMessageAndReturnsRecipient() throws Exception {
        EmailNotifier spy = spy(notifier);
        doReturn(new InternetAddress(EMAIL)).when(spy).getEmailForOrcid(ORCID);
        NsEvent event = event();

        try (MockedStatic<Transport> transport = mockStatic(Transport.class)) {
            assertEquals(EMAIL, spy.handleNotification(event));

            ArgumentCaptor<Message> message = ArgumentCaptor.forClass(Message.class);
            transport.verify(() -> Transport.send(message.capture()));
            MimeMessage sent = (MimeMessage) message.getValue();
            assertEquals(
                EMAIL, ((InternetAddress) sent.getRecipients(
                    Message.RecipientType.TO)[0]).getAddress());
            assertEquals(FROM_ADDRESS, ((InternetAddress) sent.getFrom()[0]).getAddress());
            assertEquals(FROM_NAME, ((InternetAddress) sent.getFrom()[0]).getPersonal());
            assertEquals("DataONE Test Notification for datasetChanges", sent.getSubject());
            assertTrue(sent.getContent().toString().contains("datasetChanges"));
            assertTrue(sent.getContent().toString().contains("subscribed-pid"));
            assertTrue(sent.getContent().toString().contains("new-pid"));
            verify(spy).getEmailForOrcid(ORCID);
        }
    }

    @Test
    void constructorRejectsMissingResourceTemplate() {
        when(config.getString(
            "ns.messaging.notifiers.email.templates.datasetChanges.body")).thenReturn(" ");

        try (MockedStatic<NsConfig> nsConfig = mockStatic(NsConfig.class)) {
            nsConfig.when(NsConfig::getConfig).thenReturn(config);
            IllegalStateException error =
                assertThrows(IllegalStateException.class, () -> new EmailNotifier(client));
            assertTrue(error.getMessage().contains(
                "ns.messaging.notifiers.email.templates.datasetChanges.body"));
        }
    }

    @Test
    void handleNotificationWrapsLookupFailureWithoutSending() throws Exception {
        EmailNotifier spy = spy(notifier);
        IOException cause = new IOException("lookup failed");
        doThrow(cause).when(spy).getEmailForOrcid(ORCID);

        try (MockedStatic<Transport> transport = mockStatic(Transport.class)) {
            NotificationDeliveryException error = assertThrows(
                NotificationDeliveryException.class,
                () -> spy.handleNotification(
                    event()));
            assertSame(cause, error.getCause());
            transport.verifyNoInteractions();
        }
    }

    @Test
    void handleNotificationWrapsTransportFailure() throws Exception {
        EmailNotifier spy = spy(notifier);
        doReturn(new InternetAddress(EMAIL)).when(spy).getEmailForOrcid(ORCID);
        MessagingException cause = new MessagingException("send failed");

        try (MockedStatic<Transport> transport = mockStatic(Transport.class)) {
            transport.when(() -> Transport.send(any(Message.class))).thenThrow(cause);
            NotificationDeliveryException error = assertThrows(
                NotificationDeliveryException.class,
                () -> spy.handleNotification(
                    event()));
            assertSame(cause, error.getCause());
            assertTrue(error.getMessage().contains(EMAIL));
        }
    }

    @Test
    void dailyQuotaLimitsReservationsAndReportsNextMidnightUtc()
        throws NotificationDeferredException {
        Instant beforeMidnight = Instant.parse("2026-11-30T23:59:59Z");
        EmailNotifier.DailyEmailQuota quota =
            new EmailNotifier.DailyEmailQuota("2", Clock.fixed(beforeMidnight, ZoneOffset.UTC));
        quota.reserve();
        quota.reserve();
        NotificationDeferredException deferred =
            assertThrows(NotificationDeferredException.class, quota::reserve);
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), deferred.retryAt());

    }

    @Test
    void dailyQuotaResetsOnSameInstance() throws NotificationDeferredException {
        var now = new java.util.concurrent.atomic.AtomicReference<>(
            Instant.parse("2026-11-30T23:59:59Z"));
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        EmailNotifier.DailyEmailQuota quota = new EmailNotifier.DailyEmailQuota("1", clock);
        quota.reserve();
        assertThrows(NotificationDeferredException.class, quota::reserve);
        now.set(Instant.parse("2026-12-01T00:00:00Z"));
        quota.reserve();
        assertThrows(NotificationDeferredException.class, quota::reserve);
    }

    @Test
    void dailyQuotaIsThreadSafe() throws Exception {
        EmailNotifier.DailyEmailQuota quota =
            new EmailNotifier.DailyEmailQuota("10", Clock.systemUTC());
        AtomicInteger reserved = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 100; i++) {
                executor.submit(() -> {
                    try {
                        quota.reserve();
                        reserved.incrementAndGet();
                    } catch (NotificationDeferredException expected) {
                        // Expected after the tenth reservation.
                    }
                });
            }
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(10, reserved.get());
    }

    @Test
    void absentLimitIsUnlimitedAndInvalidLimitsAreRejected() throws NotificationDeferredException {
        EmailNotifier.DailyEmailQuota quota = new EmailNotifier.DailyEmailQuota("", Clock.systemUTC());
        for (int i = 0; i < 1001; i++) {
            quota.reserve();
        }
        for (String value : new String[] {"0", "-1", "abc", "1.5", " "}) {
            assertThrows(IllegalArgumentException.class,
                () -> new EmailNotifier.DailyEmailQuota(value, Clock.systemUTC()));
        }
    }

    @Test
    void failedDeliveryConsumesSlotAndDeferredDeliverySkipsLookup() throws Exception {
        when(config.getString("ns.messaging.notifiers.email.dailyLimit", "")).thenReturn("1");
        EmailNotifier limited;
        try (MockedStatic<NsConfig> nsConfig = mockStatic(NsConfig.class)) {
            nsConfig.when(NsConfig::getConfig).thenReturn(config);
            limited = spy(new EmailNotifier(client));
        }
        doThrow(new IOException("lookup failed")).when(limited).getEmailForOrcid(ORCID);
        assertThrows(NotificationDeliveryException.class, () -> limited.handleNotification(event()));
        assertThrows(NotificationDeferredException.class, () -> limited.handleNotification(event()));
        verify(limited).getEmailForOrcid(ORCID);
    }
}
