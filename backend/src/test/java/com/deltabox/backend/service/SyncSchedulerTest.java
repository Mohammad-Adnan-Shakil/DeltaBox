package com.deltabox.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SyncSchedulerTest {

    @Mock
    private SyncService syncService;

    @Mock
    private HistoricalDataIngestionService ingestionService;

    @Mock
    private ObjectProvider<HistoricalDataIngestionService> ingestionServiceProvider;

    @Test
    void syncsCurrentYearAndTriggersHistoricalIngestion() {
        when(ingestionServiceProvider.getIfAvailable()).thenReturn(ingestionService);
        SyncScheduler scheduler = new SyncScheduler(syncService, ingestionServiceProvider);
        scheduler.setClock(Clock.fixed(Instant.parse("2027-06-15T12:00:00Z"), ZoneOffset.UTC));

        scheduler.syncAllAutomatically();

        verify(syncService).deduplicateScheduleRows(2027);
        verify(ingestionService).ingestAllHistoricalData(anyString(), eq(2027), eq(2027), eq(false));
    }

    @Test
    void continuesWithDedupeAndIngestionWhenRaceSyncFails() {
        when(ingestionServiceProvider.getIfAvailable()).thenReturn(ingestionService);
        doThrow(new RuntimeException("race sync failed")).when(syncService).syncRaces();
        SyncScheduler scheduler = new SyncScheduler(syncService, ingestionServiceProvider);
        scheduler.setClock(Clock.fixed(Instant.parse("2027-06-15T12:00:00Z"), ZoneOffset.UTC));

        scheduler.syncAllAutomatically();

        verify(syncService).deduplicateScheduleRows(2027);
        verify(ingestionService).ingestAllHistoricalData(anyString(), eq(2027), eq(2027), eq(false));
    }
}
