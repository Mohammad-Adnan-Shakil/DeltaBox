package com.deltabox.backend.service;

import com.deltabox.backend.model.Race;
import com.deltabox.backend.model.RaceDTO;
import com.deltabox.backend.repository.DriverRepository;
import com.deltabox.backend.repository.RaceRepository;
import com.deltabox.backend.repository.SyncMetaRepository;
import com.deltabox.backend.repository.TeamRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.when;

/**
 * syncRaces() must upsert by (season, round) instead of delete-and-rebuild, so race ids
 * survive repeated syncs. These tests fake out RaceRepository with an in-memory list that
 * mimics JPA's identity assignment and in-place dirty-checking, since the entities returned
 * by the fake's finders are the same references SyncService mutates.
 */
@ExtendWith(MockitoExtension.class)
class SyncServiceTest {

    private static final int CURRENT_SEASON = 2026;

    @Mock
    private DriverRepository driverRepository;

    @Mock
    private TeamRepository teamRepository;

    @Mock
    private RaceRepository raceRepository;

    @Mock
    private SyncMetaRepository syncMetaRepository;

    @Mock
    private F1ApiClient f1ApiClient;

    private List<Race> db;
    private AtomicLong idSeq;
    private SyncService syncService;

    @BeforeEach
    void setUp() {
        db = new ArrayList<>();
        idSeq = new AtomicLong(1);
        syncService = new SyncService(driverRepository, teamRepository, raceRepository, syncMetaRepository, f1ApiClient);

        when(raceRepository.findBySeasonAndRound(anyInt(), anyInt())).thenAnswer(inv -> {
            Integer season = inv.getArgument(0);
            Integer round = inv.getArgument(1);
            return db.stream()
                    .filter(r -> Objects.equals(r.getSeason(), season) && Objects.equals(r.getRound(), round))
                    .toList();
        });

        when(raceRepository.findBySeason(anyInt())).thenAnswer(inv -> {
            Integer season = inv.getArgument(0);
            return db.stream().filter(r -> Objects.equals(r.getSeason(), season)).toList();
        });

        when(raceRepository.saveAll(anyList())).thenAnswer(inv -> {
            List<Race> toSave = inv.getArgument(0);
            for (Race race : toSave) {
                if (race.getId() == null) {
                    race.setId(idSeq.getAndIncrement());
                    db.add(race);
                }
            }
            return toSave;
        });

        org.mockito.Mockito.lenient().doAnswer(inv -> {
            Race race = inv.getArgument(0);
            db.removeIf(r -> Objects.equals(r.getId(), race.getId()));
            return null;
        }).when(raceRepository).delete(any(Race.class));

        org.mockito.Mockito.lenient().when(f1ApiClient.fetchRaceResults()).thenReturn(List.of());
    }

    private void seedExisting(Race race) {
        if (race.getId() == null) {
            race.setId(idSeq.getAndIncrement());
        }
        db.add(race);
    }

    private Race scheduleRace(Integer season, Integer round, String name, String date) {
        Race race = new Race(null, name, "Circuit", "City", "Country", date, null);
        race.setSeason(season);
        race.setRound(round);
        race.setStatus("SCHEDULED");
        return race;
    }

    @Test
    void syncingSameSeasonTwiceKeepsEveryRaceIdIdentical() {
        when(f1ApiClient.fetchRaces()).thenReturn(List.of(
                new RaceDTO(1, "Australian Grand Prix", "Albert Park", "Melbourne", "Australia", "2026-03-01")
        ));

        List<Race> first = syncService.syncRaces();
        Long idAfterFirstSync = first.get(0).getId();

        List<Race> second = syncService.syncRaces();
        Long idAfterSecondSync = second.get(0).getId();

        assertThat(idAfterSecondSync).isEqualTo(idAfterFirstSync);
        assertThat(db).hasSize(1);
    }

    @Test
    void changedRaceNameIsUpdatedInPlace() {
        when(f1ApiClient.fetchRaces()).thenReturn(List.of(
                new RaceDTO(1, "Australian Grand Prix", "Albert Park", "Melbourne", "Australia", "2026-03-01")
        ));
        List<Race> first = syncService.syncRaces();
        Long originalId = first.get(0).getId();

        when(f1ApiClient.fetchRaces()).thenReturn(List.of(
                new RaceDTO(1, "Australian Grand Prix (Updated)", "Albert Park", "Melbourne", "Australia", "2026-03-01")
        ));
        List<Race> second = syncService.syncRaces();

        assertThat(second).hasSize(1);
        assertThat(second.get(0).getId()).isEqualTo(originalId);
        assertThat(second.get(0).getRaceName()).isEqualTo("Australian Grand Prix (Updated)");
    }

    @Test
    void newRoundIsInserted() {
        when(f1ApiClient.fetchRaces()).thenReturn(List.of(
                new RaceDTO(1, "Australian Grand Prix", "Albert Park", "Melbourne", "Australia", "2026-03-01")
        ));
        List<Race> first = syncService.syncRaces();
        Long round1Id = first.get(0).getId();

        when(f1ApiClient.fetchRaces()).thenReturn(List.of(
                new RaceDTO(1, "Australian Grand Prix", "Albert Park", "Melbourne", "Australia", "2026-03-01"),
                new RaceDTO(2, "Chinese Grand Prix", "Shanghai", "Shanghai", "China", "2026-03-15")
        ));
        List<Race> second = syncService.syncRaces();

        assertThat(second).hasSize(2);
        Race round1 = second.stream().filter(r -> r.getRound().equals(1)).findFirst().orElseThrow();
        Race round2 = second.stream().filter(r -> r.getRound().equals(2)).findFirst().orElseThrow();
        assertThat(round1.getId()).isEqualTo(round1Id);
        assertThat(round2.getRaceName()).isEqualTo("Chinese Grand Prix");
        assertThat(round2.getId()).isNotEqualTo(round1Id);
    }

    @Test
    void rowFromAnotherSeasonIsUntouched() {
        Race otherSeasonRace = scheduleRace(2025, 1, "Old Season Race", "2025-03-01");
        seedExisting(otherSeasonRace);
        Long otherSeasonId = otherSeasonRace.getId();

        when(f1ApiClient.fetchRaces()).thenReturn(List.of(
                new RaceDTO(1, "Australian Grand Prix", "Albert Park", "Melbourne", "Australia", "2026-03-01")
        ));

        syncService.syncRaces();

        assertThat(db).anySatisfy(r -> {
            assertThat(r.getId()).isEqualTo(otherSeasonId);
            assertThat(r.getSeason()).isEqualTo(2025);
            assertThat(r.getRaceName()).isEqualTo("Old Season Race");
        });
    }

    @Test
    void removedUnreferencedRoundIsDeleted() {
        Race staleRound = scheduleRace(CURRENT_SEASON, 5, "Stale Round", "2026-05-01");
        seedExisting(staleRound);
        Long staleId = staleRound.getId();

        when(f1ApiClient.fetchRaces()).thenReturn(List.of(
                new RaceDTO(1, "Australian Grand Prix", "Albert Park", "Melbourne", "Australia", "2026-03-01")
        ));

        syncService.syncRaces();

        assertThat(db).noneMatch(r -> Objects.equals(r.getId(), staleId));
    }
}
