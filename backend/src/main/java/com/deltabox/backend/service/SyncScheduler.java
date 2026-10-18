package com.deltabox.backend.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.LocalDate;
import java.time.Year;

@Component
@ConditionalOnProperty(name = "security.enabled", havingValue = "true", matchIfMissing = true)
public class SyncScheduler {
    private static final Logger log = LoggerFactory.getLogger(SyncScheduler.class);
    private final SyncService syncService;
    private final ObjectProvider<HistoricalDataIngestionService> ingestionServiceProvider;
    private Clock clock = Clock.systemUTC();

    public SyncScheduler(SyncService syncService,
                         ObjectProvider<HistoricalDataIngestionService> ingestionServiceProvider) {
        this.syncService = syncService;
        this.ingestionServiceProvider = ingestionServiceProvider;
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    @Scheduled(cron = "${sync.cron:0 0 6 * * *}", zone = "UTC")
    public void syncAllAutomatically() {
        int currentYear = Year.now(clock).getValue();
        String jobId = "scheduled-" + LocalDate.now(clock);

        runStep("sync teams", syncService::syncTeams);
        runStep("sync drivers", syncService::syncDrivers);
        runStep("sync races", syncService::syncRaces);
        runStep("deduplicate schedule rows", () -> syncService.deduplicateScheduleRows(currentYear));

        HistoricalDataIngestionService ingestionService = ingestionServiceProvider.getIfAvailable();
        if (ingestionService == null) {
            log.warn("Scheduled historical ingestion skipped: service is unavailable");
            return;
        }
        runStep("historical ingestion", () ->
                ingestionService.ingestAllHistoricalData(jobId, currentYear, currentYear, false));
    }

    private void runStep(String stepName, Runnable step) {
        try {
            step.run();
        } catch (Exception e) {
            log.error("Scheduled sync step failed: {}", stepName, e);
        }
    }
}