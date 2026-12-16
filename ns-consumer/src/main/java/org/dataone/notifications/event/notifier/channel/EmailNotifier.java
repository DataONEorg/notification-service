package org.dataone.notifications.event.notifier.channel;

import jakarta.enterprise.inject.Default;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import java.io.IOException;
import java.io.StringReader;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.apache.commons.configuration2.Configuration;
import org.dataone.notifications.NsConfig;
import org.dataone.notifications.event.NsEventMessage;
import org.dataone.notifications.event.notifier.NotificationDeferredException;
import org.dataone.notifications.event.notifier.NotificationListener;
import org.dataone.notifications.exception.NotificationDeliveryException;
import org.dataone.notifications.exception.UnsupportedResourceTypeException;
import org.dataone.notifications.resource.SubscriptionResourceType;
import org.dataone.notifications.util.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

@Default
public class EmailNotifier implements NotificationListener {
    private static final Logger log = LoggerFactory.getLogger(EmailNotifier.class);
    private static final List<SubscriptionResourceType> TEMPLATE_RESOURCE_TYPES =
        Arrays.stream(SubscriptionResourceType.values()).filter(
            resourceType -> resourceType != SubscriptionResourceType.testNoType
                && resourceType != SubscriptionResourceType.testType).toList();
    private static final Duration A_S_HTTP_TIMEOUT_SEC = Duration.ofSeconds(NsConfig.getConfig()
        .getInt("ns.messaging.notifiers.email.accountSvc.connectTimeoutSec", 10));
    private static final HttpClient A_S_HTTP_CLIENT =
        HttpClient.newBuilder().connectTimeout(A_S_HTTP_TIMEOUT_SEC).build();
    private static final DocumentBuilderFactory DOC_BUILDER_FACTORY = newSecureDbf();
    // DocumentBuilder is NOT thread-safe, so keep one per thread and reuse it
    private static final ThreadLocal<DocumentBuilder> DOC_BUILDER = ThreadLocal.withInitial(() -> {
        try {
            return DOC_BUILDER_FACTORY.newDocumentBuilder();
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("Unable to create DocumentBuilder", e);
        }
    });
    private final Map<SubscriptionResourceType, EmailTemplate> templates;
    private final String A_S_URL;
    private final String BEARER_TOKEN;
    private final InternetAddress FROM_ADDRESS;
    private final HttpClient accountServiceClient;
    private final DailyEmailQuota dailyQuota;
    Session session;

    /**
     * Constructor - Initializes the EmailNotifier with SMTP settings from environment variables.
     * Uses EMAIL_USERNAME and EMAIL_PASSWORD for authentication.
     */
    public EmailNotifier() throws UnsupportedEncodingException {
        this(A_S_HTTP_CLIENT);
    }

    /**
     * This constructor is package-protected because it is used for testing. It is called by the
     * public constructor, and allows a custom HttpClient to be provided for Account Service
     * requests.
     *
     * @param accountServiceClient HttpClient to use for Account Service requests (testing only)
     * @throws UnsupportedEncodingException if the FROM_ADDRESS cannot be created due to encoding
     *                                      issues
     */
    EmailNotifier(HttpClient accountServiceClient) throws UnsupportedEncodingException {
        this.accountServiceClient = accountServiceClient;
        dailyQuota = new DailyEmailQuota(
            NsConfig.getConfig().getString("ns.messaging.notifiers.email.dailyLimit", ""),
            Clock.systemUTC());
        String emailHost = NsConfig.getConfig().getString("ns.messaging.notifiers.email.host");
        String emailPort =
            NsConfig.getConfig().getString("ns.messaging.notifiers.email.port", "1025");

        Properties sessionProps = new Properties();
        sessionProps.put("mail.smtp.host", emailHost);
        sessionProps.put("mail.smtp.port", emailPort);

        String emailUsername = System.getenv("EMAIL_USERNAME");

        if(StringUtils.isBlank(emailUsername)) {
            log.debug(
                "Initializing EmailNotifier with SMTP host: {}, port: {}. Authentication is "
                    + "disabled. No credentials will be used.", emailHost, emailPort);
            sessionProps.put("mail.smtp.auth", "false");
            sessionProps.put("mail.smtp.starttls.enable", "false");
            session = Session.getInstance(sessionProps);
        } else{
            String emailPassword = System.getenv("EMAIL_PASSWORD");
            String displayPasswd =
                emailPassword != null && !emailPassword.isBlank() ? "********" : "NOT SET!";
            log.debug(
                "Initializing EmailNotifier with SMTP host: {}, port: {}, "
                    + "username: {}, and password: {}", emailHost, emailPort, emailUsername,
                displayPasswd);
            sessionProps.put("mail.smtp.auth", "true");
            sessionProps.put("mail.smtp.starttls.enable", "true");
            session = Session.getInstance(sessionProps, new jakarta.mail.Authenticator() {
                protected jakarta.mail.PasswordAuthentication getPasswordAuthentication() {
                    return new jakarta.mail.PasswordAuthentication(emailUsername, emailPassword);
                }
            });
        }

        A_S_URL = NsConfig.getConfig().getString("ns.messaging.notifiers.email.accountSvc.url");
        final String tokenRaw = System.getenv("ACCOUNT_SERVICE_BEARER_TOKEN");
        if (tokenRaw == null || tokenRaw.isBlank()) {
            throw new IllegalStateException(
                "Environment variable ACCOUNT_SERVICE_BEARER_TOKEN is required for EmailNotifier");
        }
        // Trim whitespace and remove any line breaks from token to ensure valid header
        final String token = tokenRaw.trim().replaceAll("\\s+", "");
        BEARER_TOKEN = "Bearer " + token;
        FROM_ADDRESS = new InternetAddress(
                NsConfig.getConfig().getString("ns.messaging.notifiers.email.fromAddress"),
                NsConfig.getConfig().getString("ns.messaging.notifiers.email.fromName")
        );
        templates = loadEmailTemplates(NsConfig.getConfig());
        log.debug("EmailNotifier initialized with FROM_ADDRESS: {}", FROM_ADDRESS);
    }

    private static Map<SubscriptionResourceType, EmailTemplate> loadEmailTemplates(
        Configuration config) {
        Map<SubscriptionResourceType, EmailTemplate> templates =
            new EnumMap<>(SubscriptionResourceType.class);
        for (SubscriptionResourceType resourceType : TEMPLATE_RESOURCE_TYPES) {
            String prefix = "ns.messaging.notifiers.email.templates." + resourceType.name();
            templates.put(resourceType, new EmailTemplate(
                requiredTemplateValue(config, prefix + ".subject"),
                requiredTemplateValue(config, prefix + ".body")));
        }
        return Map.copyOf(templates);
    }

    private static String requiredTemplateValue(Configuration config, String key) {
        String value = config.getString(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                "Required email template configuration is missing or blank: " + key);
        }
        return value;
    }

    private record EmailTemplate(String subject, String body) {
        String render(String template, NsEventMessage.NsEvent event) {
            return template
                .replace("{resourceType}", event.SubscriptionResourceType().name())
                .replace("{subscribedPid}", String.valueOf(event.subscribedPid()))
                .replace("{newPid}", String.valueOf(event.newPid()));
        }
    }

    /**
     * Extract the first email address of the person whose subject matches the given ORCID, from a
     * DataONE subjectInfo XML document, e.g.:
     * <pre>{@code
     * <ns2:subjectInfo xmlns:ns2="http://ns.dataone.org/service/types/v1">
     *   <person><subject>http://orcid.org/0000-...</subject>
     *     <email>someone@example.com</email>...</person>
     * </ns2:subjectInfo>
     * }</pre>
     *
     * @param xml   the subjectInfo XML
     * @param orcid the ORCID to match; any leading http:// or https:// is ignored when comparing
     */
    static String extractEmail(String xml, String orcid) throws IOException {
        String orcidNoScheme = stripScheme(orcid);
        try {
            DocumentBuilder builder = DOC_BUILDER.get();
            builder.reset();
            Document doc = builder.parse(new InputSource(new StringReader(xml)));
            NodeList persons = doc.getElementsByTagName("person");
            for (int i = 0; i < persons.getLength(); i++) {
                Element person = (Element) persons.item(i);
                NodeList subjects = person.getElementsByTagName("subject");
                if (subjects.getLength() == 0 || !stripScheme(
                    subjects.item(0).getTextContent()).equals(orcidNoScheme)) {
                    continue;
                }
                NodeList emails = person.getElementsByTagName("email");
                String email =
                    emails.getLength() == 0 ? "" : emails.item(0).getTextContent().trim();
                if (email.isEmpty()) {
                    throw new IOException(
                        "No email found for " + orcid + " in Account Service response: " + xml);
                }
                return email;
            }
            throw new IOException(
                "No person matching " + orcid + " in Account Service response: " + xml);
        } catch (SAXException e) {
            throw new IOException("Unable to parse Account Service response: " + xml, e);
        }
    }

    private static DocumentBuilderFactory newSecureDbf() {
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            // Harden against XXE
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            return dbf;
        } catch (ParserConfigurationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    // Remove any leading http:// or https://
    static String stripScheme(String subject) {
        subject = subject.trim();
        if (subject.startsWith("https://")) {
            return subject.substring(8);
        }
        if (subject.startsWith("http://")) {
            return subject.substring(7);
        }
        return subject;
    }

    @Override
    public String handleNotification(NsEventMessage.NsEvent event)
        throws UnsupportedResourceTypeException, NotificationDeliveryException,
        NotificationDeferredException {

        dailyQuota.reserve();
        InternetAddress recipientEmail = null;
        try {
            MimeMessage message = new MimeMessage(session);

            EmailTemplate template = templates.get(event.SubscriptionResourceType());
            if (template == null) {
                throw new IllegalStateException(
                    "No email template configured for resource type: "
                        + event.SubscriptionResourceType());
            }
            recipientEmail = getEmailForOrcid(event.subscriberId());

            message.setFrom(FROM_ADDRESS);
            message.setRecipient(Message.RecipientType.TO, recipientEmail);
            message.setSubject(template.render(template.subject(), event));
            message.setText(template.render(template.body(), event));
            Transport.send(message);
            log.debug("Email sent to recipientEmail: {} for event: {}", recipientEmail, event);
        } catch (Exception e) {
            String errMsg =
                "Failed to send email to recipientEmail: " + recipientEmail + " for event: " + event
                    + ", due to error: " + e.getMessage();
            log.error(errMsg);
            throw new NotificationDeliveryException(errMsg, e);
        }
        return recipientEmail.getAddress();
    }

    static final class DailyEmailQuota {
        private final int limit;
        private final Clock clock;
        private LocalDate date;
        private int reserved;

        DailyEmailQuota(String limit, Clock clock) {
            this.clock = clock;
            if (limit == null || limit.isEmpty()) {
                this.limit = 0;
            } else {
                try {
                    this.limit = Integer.parseInt(limit);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Email daily limit must be a positive integer", e);
                }
                if (this.limit <= 0) {
                    throw new IllegalArgumentException("Email daily limit must be a positive integer");
                }
            }
        }

        synchronized void reserve() throws NotificationDeferredException {
            if (limit == 0) {
                return;
            }
            LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
            if (!today.equals(date)) {
                date = today;
                reserved = 0;
            }
            if (reserved >= limit) {
                throw new NotificationDeferredException(
                    "Email daily limit (" + limit + ") reached; pausing until tomorrow",
                    today.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant());
            }
            reserved++;
        }
    }

    InternetAddress getEmailForOrcid(String subscriber) throws AddressException, IOException {

        // url-encode the subscriber string. URLEncoder uses form encoding, so need to fix spaces
        // ("+"), although ORCIDs shouldn't have spaces anyway
        String encodedSubscriber =
            URLEncoder.encode(subscriber, StandardCharsets.UTF_8).replace("+", "%20");

        URI acctSvcUrl =
            URI.create((A_S_URL.endsWith("/") ? A_S_URL : A_S_URL + "/") + encodedSubscriber);
        log.debug(
            "Retrieving email for ORCID: {} using Account Svc GET: {}", subscriber, acctSvcUrl);

        HttpRequest acctSvcRequest =
            HttpRequest.newBuilder(acctSvcUrl).timeout(A_S_HTTP_TIMEOUT_SEC)
                .header("Accept", "application/xml").header("Authorization", BEARER_TOKEN).GET()
                .build();

        try {
            HttpResponse<String> response =
                accountServiceClient.send(acctSvcRequest, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            log.debug("Response from Account Service: HTTP {}: {}", status, response.body());
            if (status < 200 || status >= 300) {
                throw new IOException(
                    "GET " + acctSvcUrl + " failed with HTTP " + status + ": " + response.body());
            }
            return new InternetAddress(extractEmail(response.body(), subscriber));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted during GET " + acctSvcUrl, e);
        }
    }
}
