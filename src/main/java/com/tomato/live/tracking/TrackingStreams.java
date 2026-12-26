package com.tomato.live.tracking;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import com.tomato.live.auth.AuthenticatedActor;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
@EnableScheduling
class TrackingStreams {
    private static final Logger log = LoggerFactory.getLogger(TrackingStreams.class);
    private final EtaService eta;
    private final Semaphore slots;
    private final long heartbeatNanos;
    private final long timeoutMillis;
    private final ExecutorService writers = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Subscriber> subscribers = ConcurrentHashMap.newKeySet();
    private volatile boolean stopping;

    TrackingStreams(EtaService eta,
                    @Value("${tomato.tracking.max-subscribers}") int maximum,
                    @Value("${tomato.tracking.heartbeat-ms}") long heartbeatMillis,
                    @Value("${tomato.tracking.stream-timeout-seconds}") long timeoutSeconds) {
        if (maximum < 1 || maximum > 5000 || heartbeatMillis < 100 || timeoutSeconds < 1 || timeoutSeconds > 86400) {
            throw new IllegalArgumentException("Invalid tracking stream configuration");
        }
        this.eta = eta;
        slots = new Semaphore(maximum);
        heartbeatNanos = TimeUnit.MILLISECONDS.toNanos(heartbeatMillis);
        timeoutMillis = TimeUnit.SECONDS.toMillis(timeoutSeconds);
    }

    SseEmitter subscribe(AuthenticatedActor actor, UUID order, Instant expires) {
        if (expires == null || !Instant.now().isBefore(expires)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (stopping || !slots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        Subscriber subscriber = null;
        try {
            var snapshot = eta.forCustomer(actor, order)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
            long remaining = Duration.between(Instant.now(), expires).toMillis();
            if (remaining <= 0) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            }
            subscriber = new Subscriber(actor.id(), expires, snapshot,
                    new SseEmitter(Math.min(remaining, timeoutMillis)));
            Subscriber active = subscriber;
            active.emitter.onCompletion(active::stop);
            active.emitter.onTimeout(active::stop);
            active.emitter.onError(error -> active.stop());
            subscribers.add(active);
            writers.execute(active::write);
            return active.emitter;
        } catch (RuntimeException failure) {
            if (subscriber != null) {
                subscribers.remove(subscriber);
            }
            slots.release();
            throw failure;
        }
    }

    int subscriberCount() {
        return subscribers.size();
    }

    @Scheduled(fixedDelayString = "${tomato.tracking.refresh-ms}")
    void refresh() {
        List<Subscriber> current = List.copyOf(subscribers);
        if (current.isEmpty() || stopping) {
            return;
        }
        Map<UUID, EtaService.OwnedSnapshot> snapshots;
        try {
            snapshots = eta.batch(current.stream().filter(s -> !s.closed).map(s -> s.order).distinct().toList());
        } catch (RuntimeException unavailable) {
            // Ownership and enablement cannot be revalidated during a database outage.
            log.warn("Tracking refresh failed ({}); closing affected streams", unavailable.getClass().getSimpleName());
            current.forEach(Subscriber::stop);
            return;
        }
        for (var subscriber : current) {
            var owned = snapshots.get(subscriber.order);
            if (owned == null || !subscriber.customer.equals(owned.customerId())
                    || !Instant.now().isBefore(subscriber.expires)) {
                subscriber.stop();
            } else {
                subscriber.publish(owned.snapshot());
            }
        }
    }

    @EventListener(ContextClosedEvent.class)
    void stop() {
        stopping = true;
        subscribers.forEach(Subscriber::stop);
    }

    @PreDestroy
    void shutdown() {
        stop();
        writers.shutdownNow();
    }

    private record Frame(TrackingSnapshot snapshot) {}
    private static final Frame HEARTBEAT = new Frame(null);
    private static final Frame STOP = new Frame(null);

    private final class Subscriber {
        private final UUID customer;
        private final UUID order;
        private final Instant expires;
        private final SseEmitter emitter;
        private final TrackingSnapshot initial;
        // Single-slot mailbox coalesces updates. Only the writer touches emitter I/O.
        private final ArrayBlockingQueue<Frame> mailbox = new ArrayBlockingQueue<>(1);
        private TrackingSnapshot latest;
        private volatile boolean closed;
        private volatile long lastWrite = System.nanoTime();

        Subscriber(UUID customer, Instant expires, TrackingSnapshot initial, SseEmitter emitter) {
            this.customer = customer;
            this.order = initial.orderId();
            this.expires = expires;
            this.initial = initial;
            this.emitter = emitter;
            this.latest = initial;
        }

        synchronized void publish(TrackingSnapshot snapshot) {
            if (closed) {
                return;
            }
            if (!snapshot.equals(latest)) {
                latest = snapshot;
                mailbox.clear();
                mailbox.offer(new Frame(snapshot));
            } else if (mailbox.isEmpty() && System.nanoTime() - lastWrite >= heartbeatNanos) {
                mailbox.offer(HEARTBEAT);
            }
        }

        synchronized void stop() {
            closed = true;
            mailbox.clear();
            mailbox.offer(STOP);
        }

        void write() {
            try {
                if (canWrite()) {
                    send(initial);
                }
                if (initial.terminal()) {
                    return;
                }
                while (canWrite()) {
                    Frame frame = mailbox.take();
                    if (frame == STOP || !canWrite()) {
                        break;
                    }
                    if (frame == HEARTBEAT) {
                        emitter.send(SseEmitter.event().comment("heartbeat"));
                    } else {
                        send(frame.snapshot());
                        if (frame.snapshot().terminal()) {
                            break;
                        }
                    }
                    lastWrite = System.nanoTime();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException | IllegalStateException disconnected) {
                // The container reports the disconnected response.
            } finally {
                stop();
                try {
                    emitter.complete();
                } finally {
                    subscribers.remove(this);
                    slots.release();
                }
            }
        }

        private boolean canWrite() {
            return !closed && Instant.now().isBefore(expires);
        }

        private void send(TrackingSnapshot snapshot) throws IOException {
            emitter.send(SseEmitter.event().name("snapshot").data(snapshot, MediaType.APPLICATION_JSON));
        }
    }
}
