package com.deltabox.backend.service;

import com.deltabox.backend.repository.*;
import com.deltabox.backend.model.HistoricalDriver;
import com.deltabox.backend.model.HistoricalRace;
import com.deltabox.backend.model.HistoricalResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

@ExtendWith(MockitoExtension.class)
public class HistoricalDataIngestionServiceTest {

    @Mock
    private HistoricalSeasonRepository seasonRepository;

    @Mock
    private HistoricalRaceRepository raceRepository;

    @Mock
    private HistoricalDriverRepository driverRepository;

    @Mock
    private HistoricalConstructorRepository constructorRepository;

    @Mock
    private HistoricalResultRepository resultRepository;

    @Mock
    private HistoricalQualifyingRepository qualifyingRepository;

    @Mock
    private HistoricalDriverStandingsRepository driverStandingsRepository;

    @Mock
    private HistoricalConstructorStandingsRepository constructorStandingsRepository;

    @Mock
    private PlatformTransactionManager transactionManager;

    @Mock
    private TransactionStatus transactionStatus;

    @InjectMocks
    private HistoricalDataIngestionService ingestionService;

    private void configureTransactionManager() {
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(transactionStatus);
    }

    @Test
    void getIngestionStatus_ShouldReturnStatus_WhenCalled() {
        // Act
        var status = ingestionService.getIngestionStatus();

        // Assert
        assertThat(status).isNotNull();
        assertThat(status.containsKey("totalRaces")).isTrue();
        assertThat(status.containsKey("totalResults")).isTrue();
        assertThat(status.containsKey("totalDrivers")).isTrue();
        assertThat(status.containsKey("totalConstructors")).isTrue();
        assertThat(status.containsKey("yearsIngested")).isTrue();
        assertThat(status.containsKey("lastUpdated")).isTrue();
    }

    @Test
    void existingResultForRaceAndDriverIsUpdatedInPlace() {
        HistoricalRace race = new HistoricalRace();
        race.setId(10L);
        HistoricalDriver driver = new HistoricalDriver();
        driver.setId(20L);
        HistoricalResult existing = new HistoricalResult();
        existing.setId(30L);

        when(raceRepository.findBySeasonYearAndRound(2025, 1)).thenReturn(Optional.of(race));
        when(driverRepository.findByDriverRef("driver")).thenReturn(Optional.of(driver));
        when(resultRepository.findByRaceIdAndDriverId(10L, 20L)).thenReturn(Optional.of(existing));

        ingestionService.storeResult(Map.of(
                "raceData", Map.of("season", "2025", "round", "1"),
                "Driver", Map.of("driverId", "driver"),
                "grid", "4",
                "position", "2",
                "points", "18",
                "status", "Finished"));

        verify(resultRepository).save(existing);
        verify(resultRepository, never()).findById(any());
        assertThat(existing.getId()).isEqualTo(30L);
        assertThat(existing.getRaceId()).isEqualTo(10L);
        assertThat(existing.getDriverId()).isEqualTo(20L);
        assertThat(existing.getFinishPosition()).isEqualTo(2);
    }

    @Test
    void existingPastSeasonIsSkippedUnlessForced() {
        configureTransactionManager();
        when(seasonRepository.findByYear(2020)).thenReturn(Optional.of(new com.deltabox.backend.model.HistoricalSeason()));
        HistoricalDataIngestionService service = spy(ingestionService);
        doNothing().when(service).ingestSeason(2020);

        service.ingestAllHistoricalData("past-skip", 2020, 2020, false);
        verify(service, never()).ingestSeason(2020);

        service.ingestAllHistoricalData("past-force", 2020, 2020, true);
        verify(service).ingestSeason(2020);
    }

    @Test
    void currentYearIsReingestedWhenForceIsFalse() {
        configureTransactionManager();
        int currentYear = java.time.Year.now(Clock.systemUTC()).getValue();
        ingestionService.setClock(Clock.fixed(
                Instant.parse(currentYear + "-06-01T00:00:00Z"), ZoneOffset.UTC));
        HistoricalDataIngestionService service = spy(ingestionService);
        doNothing().when(service).ingestSeason(currentYear);

        service.ingestAllHistoricalData("current-year", currentYear, currentYear, false);

        verify(service).ingestSeason(currentYear);
    }

    @Test
    void seasonErrorProducesCompletedWithErrors() {
        configureTransactionManager();
        HistoricalDataIngestionService service = spy(ingestionService);
        doThrow(new RuntimeException("source unavailable")).when(service).ingestSeason(2024);

        service.ingestAllHistoricalData("failed-season", 2024, 2024, true);

        Map<String, Object> progress = service.getIngestionProgress("failed-season");
        assertThat(progress.get("status")).isEqualTo("COMPLETED_WITH_ERRORS");
        assertThat(progress.get("errors").toString()).contains("2024");
        assertThat(progress.get("errors").toString()).contains("source unavailable");
    }

    @Test
    void eachSeasonUsesIndependentTransactionAndOnlyFailedSeasonRollsBack() {
        configureTransactionManager();
        HistoricalDataIngestionService service = spy(ingestionService);
        doNothing().when(service).ingestSeason(2023);
        doThrow(new RuntimeException("season two failed")).when(service).ingestSeason(2024);
        doNothing().when(service).ingestSeason(2025);

        service.ingestAllHistoricalData("three-seasons", 2023, 2025, true);

        verify(transactionManager, times(3)).getTransaction(any(TransactionDefinition.class));
        verify(transactionManager, times(2)).commit(transactionStatus);
        verify(transactionManager, times(1)).rollback(transactionStatus);

        Map<String, Object> progress = service.getIngestionProgress("three-seasons");
        assertThat(progress.get("status")).isEqualTo("COMPLETED_WITH_ERRORS");
        assertThat(progress.get("errors").toString()).contains("2024");
        assertThat(progress.get("errors").toString()).doesNotContain("2023");
        assertThat(progress.get("errors").toString()).doesNotContain("2025");
    }
}
