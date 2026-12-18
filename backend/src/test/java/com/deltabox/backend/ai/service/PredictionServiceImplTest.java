package com.deltabox.backend.ai.service;

import com.deltabox.backend.ai.dto.GridScenarioRequestDTO;
import com.deltabox.backend.ai.dto.GridScenarioResultDTO;
import com.deltabox.backend.ai.dto.PredictionRequestDTO;
import com.deltabox.backend.ai.dto.PredictionResponseDTO;
import com.deltabox.backend.dto.DriverIntelligenceResponse;
import com.deltabox.backend.exception.PredictionInputInvalidException;
import com.deltabox.backend.model.Driver;
import com.deltabox.backend.model.Race;
import com.deltabox.backend.repository.DriverRepository;
import com.deltabox.backend.repository.RaceRepository;
import com.deltabox.backend.service.MLClientService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PredictionServiceImplTest {

    @Mock
    private MLClientService mlClientService;
    @Mock
    private DriverRepository driverRepository;
    @Mock
    private RaceRepository raceRepository;
    @InjectMocks
    private PredictionServiceImpl predictionService;

    @Test
    void usesDriverCodeAndRaceSeasonRoundForV3Prediction() {
        Driver driver = new Driver();
        driver.setId(1L);
        driver.setCode("HAM");
        Race race = new Race();
        race.setId(2L);
        race.setSeason(2026);
        race.setRound(18);
        PredictionRequestDTO request = request(1L, 2L, 7);

        when(driverRepository.findById(1L)).thenReturn(Optional.of(driver));
        when(raceRepository.findById(2L)).thenReturn(Optional.of(race));
        when(mlClientService.predictV3("HAM", 2026, 18, 7)).thenReturn(Map.of());
        when(mlClientService.mapToIntelligenceResponse(Map.of()))
                .thenReturn(new DriverIntelligenceResponse());

        predictionService.predictRaceOutcome(request);

        verify(mlClientService).predictV3("HAM", 2026, 18, 7);
    }

    @Test
    void servedPositionIsRfAloneNotRfXgbAverage() {
        Driver driver = new Driver();
        driver.setId(1L);
        driver.setCode("HAM");
        Race race = new Race();
        race.setId(2L);
        race.setSeason(2026);
        race.setRound(18);
        PredictionRequestDTO request = request(1L, 2L, 7);

        DriverIntelligenceResponse mlResponse = new DriverIntelligenceResponse();
        mlResponse.setRfPrediction(4.4);
        mlResponse.setXgbPrediction(9.0);

        when(driverRepository.findById(1L)).thenReturn(Optional.of(driver));
        when(raceRepository.findById(2L)).thenReturn(Optional.of(race));
        when(mlClientService.predictV3("HAM", 2026, 18, 7)).thenReturn(Map.of());
        when(mlClientService.mapToIntelligenceResponse(Map.of())).thenReturn(mlResponse);

        PredictionResponseDTO response = predictionService.predictRaceOutcome(request);

        assertEquals(4.0, response.getPredictedPosition());
    }

    @Test
    void servedPositionClampsRfToMaxTwentyTwo() {
        Driver driver = new Driver();
        driver.setId(1L);
        driver.setCode("HAM");
        Race race = new Race();
        race.setId(2L);
        race.setSeason(2026);
        race.setRound(18);
        PredictionRequestDTO request = request(1L, 2L, 7);

        DriverIntelligenceResponse mlResponse = new DriverIntelligenceResponse();
        mlResponse.setRfPrediction(25.0);
        mlResponse.setXgbPrediction(9.0);

        when(driverRepository.findById(1L)).thenReturn(Optional.of(driver));
        when(raceRepository.findById(2L)).thenReturn(Optional.of(race));
        when(mlClientService.predictV3("HAM", 2026, 18, 7)).thenReturn(Map.of());
        when(mlClientService.mapToIntelligenceResponse(Map.of())).thenReturn(mlResponse);

        PredictionResponseDTO response = predictionService.predictRaceOutcome(request);

        assertEquals(22.0, response.getPredictedPosition());
    }

    @Test
    void driverWithoutCodeReturnsInvalidInput() {
        Driver driver = new Driver();
        driver.setId(1L);
        when(driverRepository.findById(1L)).thenReturn(Optional.of(driver));

        assertThrows(PredictionInputInvalidException.class,
                () -> predictionService.predictRaceOutcome(request(1L, 2L, 7)));
        verifyNoInteractions(mlClientService);
    }

    @Test
    void predictGridScenariosDeduplicatesGridPositionsAndPredictsEachOnce() {
        Driver driver = new Driver();
        driver.setId(1L);
        driver.setCode("HAM");
        Race race = new Race();
        race.setId(2L);
        race.setSeason(2026);
        race.setRound(18);

        when(driverRepository.findById(1L)).thenReturn(Optional.of(driver));
        when(raceRepository.findById(2L)).thenReturn(Optional.of(race));

        Map<String, Object> mlAtGrid1 = Map.of("grid", 1);
        Map<String, Object> mlAtGrid10 = Map.of("grid", 10);

        DriverIntelligenceResponse responseAtGrid1 = new DriverIntelligenceResponse();
        responseAtGrid1.setRfPrediction(3.0);
        responseAtGrid1.setPredictedRange("P1–P6");

        DriverIntelligenceResponse responseAtGrid10 = new DriverIntelligenceResponse();
        responseAtGrid10.setRfPrediction(9.0);
        responseAtGrid10.setPredictedRange("P5–P13");

        when(mlClientService.predictV3("HAM", 2026, 18, 1)).thenReturn(mlAtGrid1);
        when(mlClientService.predictV3("HAM", 2026, 18, 10)).thenReturn(mlAtGrid10);
        when(mlClientService.mapToIntelligenceResponse(mlAtGrid1)).thenReturn(responseAtGrid1);
        when(mlClientService.mapToIntelligenceResponse(mlAtGrid10)).thenReturn(responseAtGrid10);

        GridScenarioRequestDTO request = new GridScenarioRequestDTO();
        request.setDriverId(1L);
        request.setRaceId(2L);
        request.setGridPositions(List.of(1, 10, 10));

        List<GridScenarioResultDTO> results = predictionService.predictGridScenarios(request);

        assertEquals(2, results.size());
        assertEquals(1, results.get(0).getGridPosition());
        assertEquals(3.0, results.get(0).getPredictedPosition());
        assertEquals("P1–P6", results.get(0).getPredictedRange());
        assertEquals(10, results.get(1).getGridPosition());
        assertEquals(9.0, results.get(1).getPredictedPosition());
        assertEquals("P5–P13", results.get(1).getPredictedRange());

        verify(mlClientService, times(1)).predictV3("HAM", 2026, 18, 1);
        verify(mlClientService, times(1)).predictV3("HAM", 2026, 18, 10);
    }

    private PredictionRequestDTO request(long driverId, long raceId, int grid) {
        PredictionRequestDTO request = new PredictionRequestDTO();
        request.setDriverId(driverId);
        request.setRaceId(raceId);
        request.setGridPosition(grid);
        return request;
    }
}
