package com.deltabox.backend.service;

import com.deltabox.backend.model.Driver;
import com.deltabox.backend.model.DriverDTO;
import com.deltabox.backend.model.Race;
import com.deltabox.backend.model.RaceDTO;
import com.deltabox.backend.model.RaceResultDTO;
import com.deltabox.backend.model.SyncMeta;
import com.deltabox.backend.model.Team;
import com.deltabox.backend.model.TeamDTO;
import com.deltabox.backend.repository.DriverRepository;
import com.deltabox.backend.repository.RaceRepository;
import com.deltabox.backend.repository.SyncMetaRepository;
import com.deltabox.backend.repository.TeamRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@ConditionalOnProperty(name = "security.enabled", havingValue = "true", matchIfMissing = true)
public class SyncService {

    private static final Logger log = LoggerFactory.getLogger(SyncService.class);
    private static final int CURRENT_SEASON = 2026;
    private static final long CACHE_DURATION = 60 * 60 * 1000L;

    private final DriverRepository driverRepository;
    private final TeamRepository teamRepository;
    private final RaceRepository raceRepository;
    private final SyncMetaRepository syncMetaRepository;
    private final F1ApiClient f1ApiClient;

    public SyncService(DriverRepository driverRepository,
                       TeamRepository teamRepository,
                       RaceRepository raceRepository,
                       SyncMetaRepository syncMetaRepository,
                       F1ApiClient f1ApiClient) {

        this.driverRepository = driverRepository;
        this.teamRepository = teamRepository;
        this.raceRepository = raceRepository;
        this.syncMetaRepository = syncMetaRepository;
        this.f1ApiClient = f1ApiClient;
    }

    private boolean shouldSync(String key) {
        SyncMeta meta = syncMetaRepository.findById(key).orElse(null);
        long currentTime = System.currentTimeMillis();
        return meta == null || (currentTime - meta.getLastSyncTime()) >= CACHE_DURATION;
    }

    private void updateSyncTime(String key) {
        syncMetaRepository.save(new SyncMeta(key, System.currentTimeMillis()));
    }

    private void clearSyncTime(String key) {
        syncMetaRepository.deleteById(key);
    }

    public List<Driver> syncDrivers() {
        try {
            String key = "drivers";
            if (!shouldSync(key)) {
                log.info("Using cached drivers data");
                return driverRepository.findBySeasonOrderByPointsDesc(CURRENT_SEASON);
            }

            log.info("Syncing fresh drivers data");
            List<DriverDTO> dtos = f1ApiClient.fetchDrivers();
            List<Driver> drivers = new ArrayList<>();

            Map<String, Team> teamsByName = teamRepository.findAll().stream()
                    .collect(Collectors.toMap(Team::getName, Function.identity()));

            // Get existing drivers for the current season
            List<Driver> existingDrivers = driverRepository.findBySeasonOrderByPointsDesc(CURRENT_SEASON);
            Map<String, Driver> existingByCode = existingDrivers.stream()
                    .collect(Collectors.toMap(Driver::getCode, Function.identity()));

            for (DriverDTO dto : dtos) {
                // Check if driver already exists for this season
                Driver existingDriver = existingByCode.get(dto.getCode());

                if (existingDriver == null) {
                    // Create new driver only if doesn't exist
                    Driver driver = new Driver(dto.getCode(), dto.getName(), dto.getNationality());
                    driver.setSeason(CURRENT_SEASON);
                    driver.setPoints(dto.getPoints());

                    Team mappedTeam = teamsByName.get(dto.getTeam());
                    if (mappedTeam != null) {
                        driver.setTeamId(mappedTeam.getId());
                        driver.setTeam(mappedTeam.getName());
                    }

                    drivers.add(driver);
                } else {
                    // Update existing driver if needed
                    existingDriver.setName(dto.getName());
                    existingDriver.setNationality(dto.getNationality());
                    existingDriver.setPoints(dto.getPoints());

                    Team mappedTeam = teamsByName.get(dto.getTeam());
                    if (mappedTeam != null) {
                        existingDriver.setTeamId(mappedTeam.getId());
                        existingDriver.setTeam(mappedTeam.getName());
                    }

                    drivers.add(existingDriver);
                }
            }

            updateSyncTime(key);
            return driverRepository.saveAll(drivers);

        } catch (Exception e) {
            log.error("Error syncing drivers", e);
            throw e;
        }
    }

    public List<Team> syncTeams() {
        try {
            String key = "teams";
            if (!shouldSync(key)) {
                log.info("Using cached teams data");
                return teamRepository.findAll();
            }

            log.info("Syncing fresh teams data");
            List<TeamDTO> dtos = f1ApiClient.fetchTeams();
            List<Team> teams = new ArrayList<>();

            for (TeamDTO dto : dtos) {
                Team team = teamRepository.findByName(dto.getName());
                if (team == null) {
                    team = new Team(dto.getName(), dto.getNationality());
                } else {
                    team.setNationality(dto.getNationality());
                }
                teams.add(team);
            }

            updateSyncTime(key);
            return teamRepository.saveAll(teams);

        } catch (Exception e) {
            log.error("Error syncing teams", e);
            throw e;
        }
    }

    @Transactional
    public List<Race> syncRaces() {
        try {
            // Force sync drivers to get current championship points
            clearSyncTime("drivers");
            syncDrivers();

            String key = "races";
            if (!shouldSync(key)) {
                log.info("Using cached races data");
                deduplicateScheduleRows(CURRENT_SEASON);
                return raceRepository.findBySeasonAndDriverIdIsNullOrderByDateAsc(CURRENT_SEASON);
            }

            log.info("Syncing fresh races data");
            List<RaceDTO> calendar = f1ApiClient.fetchRaces();
            List<RaceResultDTO> results = f1ApiClient.fetchRaceResults();

            log.info("Fetched {} races from F1 API", calendar.size());
            log.info("Fetched {} race results from F1 API", results.size());

            Map<Integer, List<RaceResultDTO>> resultsByRound = results.stream()
                    .collect(Collectors.groupingBy(RaceResultDTO::getRound));

            Map<String, Driver> driversByCode = new HashMap<>();
            for (Driver driver : driverRepository.findAll()) {
                if (driver.getCode() != null) {
                    driversByCode.put(driver.getCode().toUpperCase(), driver);
                }
            }

            List<Race> rowsToPersist = new ArrayList<>();
            java.util.Set<Integer> roundsInCalendar = new java.util.HashSet<>();
            LocalDate today = LocalDate.now();

            for (RaceDTO raceDto : calendar) {
                Integer round = raceDto.getRound();
                roundsInCalendar.add(round);

                List<Race> existingForRound = raceRepository.findBySeasonAndRound(CURRENT_SEASON, round);
                Race scheduleRow = existingForRound.stream()
                        .filter(r -> r.getDriverId() == null)
                        .findFirst()
                        .orElse(null);
                Map<Long, Race> existingResultsByDriver = existingForRound.stream()
                        .filter(r -> r.getDriverId() != null)
                        .collect(Collectors.toMap(Race::getDriverId, Function.identity(), (a, b) -> a));

                LocalDate raceDate = parseDateOrMin(raceDto.getDate());
                List<RaceResultDTO> completedRows = resultsByRound.getOrDefault(round, List.of());
                boolean completed = !completedRows.isEmpty() && !raceDate.isAfter(today);

                if (scheduleRow == null) {
                    scheduleRow = new Race(null, raceDto.getRaceName(), raceDto.getCircuitName(),
                            raceDto.getLocation(), raceDto.getCountry(), raceDto.getDate(), null);
                    scheduleRow.setSeason(CURRENT_SEASON);
                    scheduleRow.setRound(round);
                } else {
                    scheduleRow.setRaceName(raceDto.getRaceName());
                    scheduleRow.setCircuitName(raceDto.getCircuitName());
                    scheduleRow.setLocation(raceDto.getLocation());
                    scheduleRow.setCountry(raceDto.getCountry());
                    scheduleRow.setDate(raceDto.getDate());
                }
                scheduleRow.setStatus(completed ? "COMPLETED" : "SCHEDULED");
                rowsToPersist.add(scheduleRow);

                if (completed) {
                    for (RaceResultDTO result : completedRows) {
                        Driver driver = driversByCode.get(result.getDriverCode());
                        if (driver == null) {
                            continue;
                        }

                        Race resultRow = existingResultsByDriver.get(driver.getId());
                        if (resultRow == null) {
                            resultRow = new Race(driver.getId(), result.getRaceName(), result.getCircuitName(),
                                    result.getLocation(), result.getCountry(), result.getDate(), result.getPosition());
                            resultRow.setSeason(CURRENT_SEASON);
                            resultRow.setRound(round);
                        } else {
                            resultRow.setRaceName(result.getRaceName());
                            resultRow.setCircuitName(result.getCircuitName());
                            resultRow.setLocation(result.getLocation());
                            resultRow.setCountry(result.getCountry());
                            resultRow.setDate(result.getDate());
                            resultRow.setPosition(result.getPosition());
                        }
                        resultRow.setStatus("COMPLETED");
                        rowsToPersist.add(resultRow);
                    }
                }
            }

            List<Race> saved = raceRepository.saveAll(rowsToPersist);

            // Rounds that no longer appear in the API response: drop them, but never
            // touch rows belonging to another season, and keep anything referenced elsewhere.
            for (Race existing : raceRepository.findBySeason(CURRENT_SEASON)) {
                if (existing.getRound() != null && !roundsInCalendar.contains(existing.getRound())) {
                    if (isReferencedElsewhere(existing)) {
                        log.warn("Keeping race id={} season={} round={}: still referenced elsewhere",
                                existing.getId(), existing.getSeason(), existing.getRound());
                    } else {
                        raceRepository.delete(existing);
                    }
                }
            }

            deduplicateScheduleRows(CURRENT_SEASON);
            updateSyncTime(key);
            return saved.stream()
                    .filter(r -> r.getDriverId() == null)
                    .sorted(Comparator.comparing(r -> Objects.requireNonNullElse(r.getRound(), Integer.MAX_VALUE)))
                    .toList();

        } catch (Exception e) {
            log.error("Error syncing races", e);
            throw e;
        }
    }

    /**
     * No table currently stores a foreign key to race.id (historical_result and
     * historical_qualifying reference historical_race, a separate table). This is an
     * explicit extension point so a future reference doesn't get silently deleted.
     */
    private boolean isReferencedElsewhere(Race race) {
        return false;
    }

    public void deduplicateScheduleRows(int season) {
        List<Race> scheduleRows = raceRepository.findBySeasonAndDriverIdIsNull(season);
        if (scheduleRows.isEmpty()) {
            return;
        }

        Map<String, Race> unique = new LinkedHashMap<>();
        for (Race race : scheduleRows) {
            String key = race.getRound() != null
                    ? "round-" + race.getRound()
                    : "fallback-" + race.getRaceName() + "-" + race.getDate();
            unique.putIfAbsent(key, race);
        }

        List<Race> duplicates = scheduleRows.stream()
                .filter(race -> unique.values().stream().noneMatch(kept -> kept.getId().equals(race.getId())))
                .toList();

        if (!duplicates.isEmpty()) {
            raceRepository.deleteAllInBatch(duplicates);
            log.info("Removed {} duplicate race schedule rows", duplicates.size());
        }
    }

    private static LocalDate parseDateOrMin(String date) {
        try {
            return LocalDate.parse(date);
        } catch (Exception ex) {
            return LocalDate.MIN;
        }
    }
}
