package com.deltabox.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class HistoricalBackfillRunnerTest {

    @Mock
    private HistoricalDataIngestionService ingestionService;

    @Mock
    private ApplicationArguments arguments;

    @Test
    void completedBackfillExitsWithZero() {
        when(ingestionService.getIngestionProgress("backfill-2027-06-15"))
                .thenReturn(progress("RUNNING", 2027, List.of()))
                .thenReturn(progress("COMPLETED", 2027, List.of()));
        AtomicInteger exitCode = new AtomicInteger(-1);
        HistoricalBackfillRunner runner = runner(Duration.ofSeconds(1), exitCode::set);

        runner.run(arguments);

        assertThat(exitCode).hasValue(0);
        verify(ingestionService).ingestAllHistoricalData("backfill-2027-06-15", 2027, 2027, false);
    }

    @Test
    void completedWithErrorsExitsWithOne() {
        when(ingestionService.getIngestionProgress("backfill-2027-06-15"))
                .thenReturn(progress("COMPLETED_WITH_ERRORS", 2027, List.of("Year 2027: failed")));
        AtomicInteger exitCode = new AtomicInteger(-1);

        runner(Duration.ofSeconds(1), exitCode::set).run(arguments);

        assertThat(exitCode).hasValue(1);
    }

    @Test
    void neverTerminatingBackfillExitsWithTwoOnTimeout() {
        when(ingestionService.getIngestionProgress("backfill-2027-06-15"))
                .thenReturn(progress("IN_PROGRESS", 2027, List.of()));
        AtomicInteger exitCode = new AtomicInteger(-1);

        runner(Duration.ZERO, exitCode::set).run(arguments);

        assertThat(exitCode).hasValue(2);
    }

    @Test
    void createsRunnerWhenBackfillIsEnabled() {
        new ApplicationContextRunner()
                .withInitializer(context -> context.getBeanFactory().registerSingleton(
                        "historicalDataIngestionService", mock(HistoricalDataIngestionService.class)))
                .withBean(HistoricalBackfillRunner.class)
                .withPropertyValues(
                        "ingestion.backfill.enabled=true",
                        "ingestion.backfill.from-year=2026",
                        "ingestion.backfill.to-year=2026",
                        "ingestion.backfill.exit-after=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(HistoricalBackfillRunner.class);
                    assertThat(context.getBeansOfType(HistoricalBackfillRunner.class)).hasSize(1);
                });
    }

    @Test
    void doesNotCreateRunnerWhenBackfillIsDisabled() {
        new ApplicationContextRunner()
                .withBean(HistoricalBackfillRunner.class)
                .run(context -> assertThat(context).doesNotHaveBean(HistoricalBackfillRunner.class));
    }

    private HistoricalBackfillRunner runner(Duration timeout,
                                            HistoricalBackfillRunner.ExitHandler exitHandler) {
        return new HistoricalBackfillRunner(
                ingestionService,
                Clock.fixed(Instant.parse("2027-06-15T12:00:00Z"), ZoneOffset.UTC),
                2027,
                2027,
                false,
                true,
                timeout,
                Duration.ZERO,
                duration -> { },
                exitHandler);
    }

    private Map<String, Object> progress(String status, int currentYear, List<String> errors) {
        return Map.of(
                "status", status,
                "currentYear", currentYear,
                "totalYears", 1,
                "errors", errors);
    }
}
