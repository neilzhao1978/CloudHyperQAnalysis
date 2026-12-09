package com.cib.hyperqcloud.delivery;

import com.cib.hyperqcloud.AppProperties;
import com.cib.hyperqcloud.storage.ObjectStore;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

// Sends each finished exam in exam_queue to the configured endpoint on its own thread, so long native
// analyses on the shared scheduler never delay deliveries. The queue entry is removed only after the
// endpoint acknowledges that exact exam; every other outcome is retried with exponential backoff.
@Component
public class ExamDeliveryWorker {
    private static final Logger LOG = LoggerFactory.getLogger(ExamDeliveryWorker.class);
    private static final int BATCH_SIZE = 50;
    private static final int MAX_REPLY_BYTES = 64 * 1024;
    private final ExamDeliveryRepository deliveries;
    private final AppProperties.Delivery settings;
    private final boolean workerEnabled;
    private final ObjectStore storage;
    private final JsonMapper json;
    private final URI endpoint;
    private final HttpClient http;
    private ScheduledExecutorService thread;

    public ExamDeliveryWorker(ExamDeliveryRepository deliveries, AppProperties properties, ObjectStore storage,
                              JsonMapper json) {
        this.deliveries = deliveries;
        this.settings = properties.delivery();
        this.workerEnabled = properties.workerEnabled();
        this.storage = storage;
        this.json = json;
        this.endpoint = settings.enabled() ? endpoint(settings.endpoint()) : null;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    static URI endpoint(String value) {
        try {
            URI uri = new URI(value.trim());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if ((scheme.equals("http") || scheme.equals("https")) && uri.getHost() != null && uri.getFragment() == null) {
                return uri;
            }
        } catch (URISyntaxException ignored) { }
        throw new IllegalStateException("Set DELIVERY_ENDPOINT to an absolute http or https URL.");
    }

    public boolean enabled() { return endpoint != null; }

    // Scheme, host, port, and path only: user info and query strings may carry credentials.
    public String endpointDescription() {
        if (endpoint == null) return null;
        try {
            return new URI(endpoint.getScheme(), null, endpoint.getHost(), endpoint.getPort(), endpoint.getPath(), null, null).toString();
        } catch (URISyntaxException e) { return endpoint.getScheme() + "://" + endpoint.getHost(); }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!workerEnabled) return;
        if (endpoint == null) {
            LOG.info("Exam delivery is disabled; finished exams remain in exam_queue. Set DELIVERY_ENDPOINT to enable it.");
            return;
        }
        thread = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread worker = new Thread(task, "exam-delivery");
            worker.setDaemon(true);
            return worker;
        });
        thread.scheduleWithFixedDelay(this::tick, 0, settings.pollInterval().toMillis(), TimeUnit.MILLISECONDS);
        if (settings.logPayload()) {
            LOG.info("Exam delivery thread started for {} (delivery JSON payload logging enabled; logs contain patient details and signed download URLs)",
                    endpointDescription());
        } else {
            LOG.info("Exam delivery thread started for {}", endpointDescription());
        }
    }

    @PreDestroy
    public void stop() throws InterruptedException {
        if (thread == null) return;
        thread.shutdownNow();
        thread.awaitTermination(10, TimeUnit.SECONDS);
    }

    private void tick() {
        // An escaped exception would cancel all later runs of this scheduled task.
        try { deliverDue(); }
        catch (Exception e) { LOG.warn("Exam delivery will retry on the next poll: {}", e.getClass().getSimpleName()); }
    }

    // Returns the number of exams the endpoint acknowledged in this pass.
    public synchronized int deliverDue() {
        if (endpoint == null) return 0;
        int delivered = 0;
        for (String examId : deliveries.dueExamIds(Instant.now(), BATCH_SIZE)) {
            if (Thread.currentThread().isInterrupted()) break;
            // One exam's database failure must not block the entries queued after it.
            try {
                var claim = deliveries.claim(examId, Instant.now());
                if (claim.isPresent() && send(claim.get())) delivered++;
            } catch (Exception e) {
                LOG.warn("Exam {} delivery will retry on the next poll: {}", examId, e.getClass().getSimpleName());
            }
        }
        return delivered;
    }

    private boolean send(ExamDeliveryRepository.Claim claim) {
        Outcome outcome;
        try {
            outcome = post(json.writeValueAsBytes(payload(claim)), claim.examId(), claim.deliveryId(), claim.attempt());
        } catch (InterruptedException e) {
            // Shutting down: the SENDING row is resent with the same delivery ID after restart.
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            LOG.warn("Exam {} delivery could not be prepared: {}", claim.examId(), e.getClass().getSimpleName());
            outcome = Outcome.failed(null, "The exam could not be prepared for delivery.");
        }
        Instant now = Instant.now();
        if (outcome.acknowledged()) {
            deliveries.delivered(claim.deliveryId(), outcome.httpStatus(), now);
            LOG.info("Exam {} delivered (attempt {})", claim.examId(), claim.attempt());
            return true;
        }
        deliveries.failed(claim.deliveryId(), outcome.httpStatus(), outcome.message(), now, now.plus(retryDelay(claim.attempt())));
        LOG.warn("Exam {} delivery attempt {} failed: {}", claim.examId(), claim.attempt(), outcome.message());
        return false;
    }

    private ExamDeliveryPayload payload(ExamDeliveryRepository.Claim claim) {
        Instant sentAt = Instant.now();
        // Computed before signing, so the stated expiry is never later than the URL's own.
        Instant expiresAt = sentAt.plus(settings.downloadLifetime());
        var artifacts = claim.artifacts().stream().map(a -> new ExamDeliveryPayload.Artifact(a.id(), a.kind(),
                ExamDeliveryPayload.role(a.kind(), a.fileName()), a.fileName(), a.sizeBytes(), a.objectKey(), a.objectUrl(),
                a.uploadedBy(), storage.downloadUrl(a.objectKey(), settings.downloadLifetime()), expiresAt)).toList();
        return new ExamDeliveryPayload(ExamDeliveryPayload.SCHEMA_VERSION, claim.deliveryId(), claim.attempt(),
                claim.queuedAt(), sentAt, claim.exam(), claim.recording(), artifacts);
    }

    private Outcome post(byte[] body, String examId, String deliveryId, int attempt) throws InterruptedException {
        var request = HttpRequest.newBuilder(endpoint).timeout(settings.requestTimeout())
                .header("Content-Type", "application/json; charset=utf-8").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (settings.token() != null && !settings.token().isBlank()) {
            request.header("Authorization", "Bearer " + settings.token().trim());
        }
        if (settings.logPayload()) {
            LOG.info("Exam {} delivery {} attempt {} sent JSON to {}: {}", examId, deliveryId, attempt,
                    endpointDescription(), new String(body, StandardCharsets.UTF_8));
        }
        HttpResponse<InputStream> response;
        byte[] reply;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream stream = response.body()) { reply = stream.readNBytes(MAX_REPLY_BYTES); }
        } catch (HttpTimeoutException e) {
            return Outcome.failed(null, "The delivery endpoint did not reply in time.");
        } catch (IOException e) {
            return Outcome.failed(null, "The delivery endpoint could not be reached.");
        }
        int status = response.statusCode();
        if (settings.logPayload()) {
            String responseBody = reply.length == 0 ? "<empty>" : new String(reply, StandardCharsets.UTF_8);
            LOG.info("Exam {} delivery {} attempt {} received HTTP {} response: {}", examId, deliveryId, attempt,
                    status, responseBody);
        }
        if (status < 200 || status > 299) return Outcome.failed(status, "The delivery endpoint replied with an error status.");
        JsonNode acknowledgement;
        try { acknowledgement = json.readTree(reply); }
        catch (Exception e) { acknowledgement = null; }
        if (acknowledgement == null || !acknowledgement.isObject()) {
            return Outcome.failed(status, "The delivery endpoint reply is not a JSON object.");
        }
        if (!"OK".equals(acknowledgement.path("status").asString(""))) {
            JsonNode message = acknowledgement.path("message");
            String reason = message.isString() ? message.stringValue().strip() : "";
            return Outcome.failed(status, reason.isEmpty() ? "The delivery endpoint did not reply with status OK."
                    : "The delivery endpoint rejected the exam: " + reason.substring(0, Math.min(reason.length(), 500)));
        }
        if (!examId.equals(acknowledgement.path("examId").asString(""))) {
            return Outcome.failed(status, "The delivery endpoint acknowledged a different exam.");
        }
        return new Outcome(true, status, null);
    }

    private Duration retryDelay(int attempt) {
        Duration delay = settings.retryDelay().multipliedBy(1L << Math.min(attempt - 1, 20));
        return delay.compareTo(settings.maxRetryDelay()) > 0 ? settings.maxRetryDelay() : delay;
    }

    private record Outcome(boolean acknowledged, Integer httpStatus, String message) {
        static Outcome failed(Integer httpStatus, String message) { return new Outcome(false, httpStatus, message); }
    }
}
