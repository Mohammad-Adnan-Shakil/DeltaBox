package com.deltabox.backend.service;

/*
 * Run a backfill against the configured database:
 * .\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--ingestion.backfill.enabled=true --ingestion.backfill.from-year=1950"
 */

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.Year;
import java.util.List;
import java.util.Map;

@Component
@ConditionalOnProperty(name = "ingestion.backfill.enabled", havingValue = "true", matchIfMissing = false)
public class HistoricalBackfillRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(HistoricalBackfillRunner.class);
    private static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(5);

    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    interface ExitHandler {
        void exit(int code);
    }

    private final HistoricalDataIngestionService ingestionService;
    private final Clock clock;
    private final Integer fromYear;
    private final Integer toYear;
    private final boolean force;
    private final boolean exitAfter;
    private final Duration timeout;
    private final Duration pollInterval;
    private final Sleeper sleeper;
    private final ExitHandler exitHandler;

    @Autowired
    public HistoricalBackfillRunner(
            HistoricalDataIngestionService ingestionService,
            ConfigurableApplicationContext applicationContext,
            @Value("${ingestion.backfill.from-year}") Integer fromYear,
            @Value("${ingestion.backfill.to-year:}") String toYear,
            @Value("${ingestion.backfill.force:false}") boolean force,
            @Value("${ingestion.backfill.exit-after:true}") boolean exitAfter,
            @Value("${ingestion.backfill.timeout-minutes:60}") long timeoutMinutes) {
        this(
                ingestionService,
                Clock.systemUTC(),
                fromYear,
                parseToYear(toYear, Clock.systemUTC()),
                force,
                exitAfter,
                Duration.ofMinutes(timeoutMinutes),
                DEFAULT_POLL_INTERVAL,
                duration -> Thread.sleep(duration.toMillis()),
                code -> System.exit(SpringApplication.exit(applicationContext, () -> code)));
    }

    HistoricalBackfillRunner(
            HistoricalDataIngestionService ingestionService,
            Clock clock,
            Integer fromYear,
            Integer toYear,
            boolean force,
            boolean exitAfter,
            Duration timeout,
            Duration pollInterval,
            Sleeper sleeper,
            ExitHandler exitHandler) {
        this.ingestionService = ingestionService;
        this.clock = clock;
        this.fromYear = fromYear;
        this.toYear = toYear;
        this.force = force;
        this.exitAfter = exitAfter;
        this.timeout = timeout;
        this.pollInterval = pollInterval;
        this.sleeper = sleeper;
        this.exitHandler = exitHandler;
    }

    @Override
    public void run(ApplicationArguments args) {
        String jobId = "backfill-" + LocalDate.now(clock);
        ingestionService.ingestAllHistoricalData(jobId, fromYear, toYear, force);
        long deadline = System.nanoTime() + timeout.toNanos();

        while (true) {
            Map<String, Object> progress = ingestionService.getIngestionProgress(jobId);
            String status = String.valueOf(progress.get("status"));
            int completed = completedCount(progress, status);
            log.info("Historical backfill progress: status={}, current year={}, completed seasons={}",
                    status, progress.get("currentYear"), completed);

            if (isTerminal(status)) {
                int errors = errorCount(progress);
                log.info("Historical backfill finished: status={}, seasons done={}, errors={}",
                        status, completed, errors);
                exitIfConfigured(exitCode(status));
                return;
            }

            if (System.nanoTime() >= deadline) {
                log.error("Historical backfill timed out after {} minutes", timeout.toMinutes());
                exitIfConfigured(2);
                return;
            }

            try {
                sleeper.sleep(pollInterval);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Historical backfill polling interrupted", e);
            }
        }
    }

    private void exitIfConfigured(int code) {
        if (exitAfter) {
            exitHandler.exit(code);
        }
    }

    private int completedCount(Map<String, Object> progress, String status) {
        if (isTerminal(status)) {
            Object totalYears = progress.get("totalYears");
            if (totalYears instanceof Number) {
                return Math.max(0, ((Number) totalYears).intValue() - errorCount(progress));
            }
        }
        Object current = progress.get("currentYear");
        if (!(current instanceof Number)) {
            return 0;
        }
        return Math.max(0, ((Number) current).intValue() - fromYear);
    }

    private int errorCount(Map<String, Object> progress) {
        Object errors = progress.get("errors");
        return errors instanceof List<?> ? ((List<?>) errors).size() : 0;
    }

    private int exitCode(String status) {
        return "COMPLETED".equals(status) ? 0 : 1;
    }

    private boolean isTerminal(String status) {
        return "COMPLETED".equals(status)
                || "COMPLETED_WITH_ERRORS".equals(status)
                || "FAILED".equals(status);
    }

    private static int parseToYear(String value, Clock clock) {
        return value == null || value.isBlank() ? Year.now(clock).getValue() : Integer.parseInt(value);
    }
}
