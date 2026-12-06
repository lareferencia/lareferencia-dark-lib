package org.lareferencia.contrib.dark.worker;

import jakarta.annotation.PreDestroy;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lareferencia.contrib.dark.domain.DarkTrackingRecord;
import org.lareferencia.contrib.dark.repositories.DarkTrackingRepository;
import org.lareferencia.contrib.dark.services.DarkErrorCodec;
import org.lareferencia.contrib.dark.services.DarkProperties;
import org.lareferencia.core.repository.jpa.NetworkRepository;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Revisit explicit pre-reservation refusals even when the last harvesting page has finished. */
@Component
public class DarkReservationRecovery {
    private static final Logger log = LogManager.getLogger(DarkReservationRecovery.class);
    private record Source(String naan, Long network, Long snapshot) {}

    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "dark-pending-reservations");
        thread.setDaemon(true);
        return thread;
    });
    private final DarkTrackingRepository tracking;
    private final NetworkRepository networks;
    private final ApplicationContext context;
    private final DarkErrorCodec errors;
    private final DarkProperties properties;
    private final TransactionTemplate page;

    public DarkReservationRecovery(DarkTrackingRepository tracking, NetworkRepository networks, ApplicationContext context,
            DarkErrorCodec errors, DarkProperties properties, PlatformTransactionManager transactions) {
        this.tracking = tracking;
        this.networks = networks;
        this.context = context;
        this.errors = errors;
        this.properties = properties;
        this.page = new TransactionTemplate(transactions);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (context.containsBean("darkStageWorker")) timer.scheduleWithFixedDelay(() -> {
            try {
                sweep();
            } catch (RuntimeException failure) {
                log.warn("Cannot scan deferred dARK reservations", failure);
            }
        }, 0, 10, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void stop() { timer.shutdownNow(); }

    private void sweep() {
        String naan = "", oai = "";
        while (!timer.isShutdown()) {
            var rows = tracking.pendingReservations(naan, oai, PageRequest.of(0, 100));
            if (rows.isEmpty()) return;
            var groups = new LinkedHashMap<Source, List<String>>();
            for (var row : rows) {
                var pending = errors.readPendingReservation(row.getLastError());
                if (pending != null && pending.due(Instant.now(), properties)) {
                    var source = new Source(row.getArkNaan(), row.getSourceNetworkId(), row.getSourceSnapshotId());
                    groups.computeIfAbsent(source, ignored -> new ArrayList<>()).add(row.getOaiId());
                }
            }
            for (var group : groups.entrySet()) {
                if (timer.isShutdown()) return;
                var source = group.getKey();
                try {
                    page.executeWithoutResult(status -> {
                        var network = networks.findById(source.network()).orElseThrow();
                        context.getBean("darkStageWorker", DarkStageWorker.class)
                                .retryReservations(network, source.snapshot(), source.naan(), group.getValue());
                    });
                } catch (RuntimeException failure) {
                    log.warn("Cannot recover deferred reservations for network {} snapshot {}",
                            source.network(), source.snapshot(), failure);
                }
            }
            DarkTrackingRecord last = rows.get(rows.size() - 1);
            naan = last.getArkNaan();
            oai = last.getOaiId();
        }
    }
}
