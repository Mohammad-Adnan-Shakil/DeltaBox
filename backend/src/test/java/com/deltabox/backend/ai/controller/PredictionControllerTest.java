package com.deltabox.backend.ai.controller;

import com.deltabox.backend.ai.dto.GridScenarioRequestDTO;
import com.deltabox.backend.ai.dto.GridScenarioResultDTO;
import com.deltabox.backend.ai.dto.PredictionRequestDTO;
import com.deltabox.backend.ai.dto.PredictionResponseDTO;
import com.deltabox.backend.ai.service.PredictionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import jakarta.validation.Validation;
import jakarta.validation.Validator;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
public class PredictionControllerTest {

    @Mock
    private PredictionService predictionService;

    @InjectMocks
    private PredictionController predictionController;

    private MockMvc mockMvc;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(predictionController).build();
        objectMapper = new ObjectMapper();
    }

    @Test
    void predict_HappyPath_ValidInput_ReturnsPredictionResponse() throws Exception {
        // Arrange
        PredictionRequestDTO request = new PredictionRequestDTO();
        request.setDriverId(1L);
        request.setRaceId(1L);
        request.setGridPosition(5);

        PredictionResponseDTO mockResponse = new PredictionResponseDTO();
        mockResponse.setPredictedPosition(3);
        mockResponse.setRfPrediction(2.8);
        mockResponse.setXgbPrediction(3.2);
        mockResponse.setModelAgreement(true);
        mockResponse.setPredictedRange("P1-P5");
        mockResponse.setTopFeatures(List.of(Map.of("feature", "grid_position", "importance", 0.9)));

        when(predictionService.predictRaceOutcome(any(PredictionRequestDTO.class)))
                .thenReturn(mockResponse);

        // Act & Assert
        mockMvc.perform(post("/api/ai/predict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Prediction successful"))
                .andExpect(jsonPath("$.data.predictedPosition").value(3))
                .andExpect(jsonPath("$.data.rfPrediction").value(2.8))
                .andExpect(jsonPath("$.data.xgbPrediction").value(3.2))
                .andExpect(jsonPath("$.data.modelAgreement").value(true))
                .andExpect(jsonPath("$.data.predictedRange").value("P1-P5"))
                .andExpect(jsonPath("$.data.topFeatures").isArray());
    }

    @Test
    void predict_InvalidInput_MissingDriverId_ReturnsBadRequest() throws Exception {
        // Arrange - missing driverId (violates @NotNull)
        String invalidRequest = """
                {
                    "raceId": 1,
                    "gridPosition": 5
                }
                """;

        // Act & Assert
        mockMvc.perform(post("/api/ai/predict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidRequest))
                .andExpect(status().isBadRequest());
    }

    @Test
    void predict_InvalidInput_GridPositionOutOfRange_ReturnsBadRequest() throws Exception {
        // Arrange - gridPosition exceeds max (22)
        String invalidRequest = """
                {
                    "driverId": 1,
                    "raceId": 1,
                    "gridPosition": 23
                }
                """;

        // Act & Assert
        mockMvc.perform(post("/api/ai/predict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidRequest))
                .andExpect(status().isBadRequest());
    }

    @Test
    void gridPosition22IsAcceptedAnd23IsRejected() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

        PredictionRequestDTO valid = new PredictionRequestDTO();
        valid.setDriverId(1L);
        valid.setRaceId(1L);
        valid.setGridPosition(22);
        assertEquals(0, validator.validate(valid).size());

        PredictionRequestDTO invalid = new PredictionRequestDTO();
        invalid.setDriverId(1L);
        invalid.setRaceId(1L);
        invalid.setGridPosition(23);
        assertEquals(1, validator.validate(invalid).size());
    }

    @Test
    void predict_ModelDisagreement_DivergingPredictions_ReturnsModelAgreementFalse() throws Exception {
        // Arrange
        PredictionRequestDTO request = new PredictionRequestDTO();
        request.setDriverId(1L);
        request.setRaceId(1L);
        request.setGridPosition(10);

        // Mock response indicating model disagreement
        PredictionResponseDTO mockResponse = new PredictionResponseDTO();
        mockResponse.setPredictedPosition(8);
        mockResponse.setRfPrediction(5.0);
        mockResponse.setXgbPrediction(11.0);
        mockResponse.setModelAgreement(false);
        mockResponse.setPredictedRange("P5-P12");
        mockResponse.setTopFeatures(List.of(
                Map.of("feature", "grid_position", "importance", 0.7),
                Map.of("feature", "driver_form", "importance", 0.6)
        ));

        when(predictionService.predictRaceOutcome(any(PredictionRequestDTO.class)))
                .thenReturn(mockResponse);

        // Act & Assert
        mockMvc.perform(post("/api/ai/predict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.modelAgreement").value(false))
                .andExpect(jsonPath("$.data.rfPrediction").value(5.0))
                .andExpect(jsonPath("$.data.xgbPrediction").value(11.0));
    }

    @Test
    void predict_MissingFeatureData_InsufficientHistory_ReturnsGracefulDegradation() throws Exception {
        // Arrange - driver with limited history
        PredictionRequestDTO request = new PredictionRequestDTO();
        request.setDriverId(1L);
        request.setRaceId(1L);
        request.setGridPosition(15);

        // Mock response with graceful degradation
        PredictionResponseDTO mockResponse = new PredictionResponseDTO();
        mockResponse.setPredictedPosition(14);
        mockResponse.setRfPrediction(13.5);
        mockResponse.setXgbPrediction(14.5);
        mockResponse.setModelAgreement(true);
        mockResponse.setPredictedRange("P10-P18");
        mockResponse.setInsufficientData(true);
        mockResponse.setTopFeatures(List.of(Map.of("feature", "grid_position", "importance", 0.95)));

        when(predictionService.predictRaceOutcome(any(PredictionRequestDTO.class)))
                .thenReturn(mockResponse);

        // Act & Assert
        mockMvc.perform(post("/api/ai/predict")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.predictedRange").value("P10-P18"))
                .andExpect(jsonPath("$.data.insufficientData").value(true));
    }

    @Test
    void predictScenarios_ValidInput_ReturnsScenarioListShape() throws Exception {
        GridScenarioRequestDTO request = new GridScenarioRequestDTO();
        request.setDriverId(1L);
        request.setRaceId(1L);
        request.setGridPositions(List.of(1, 10));

        List<GridScenarioResultDTO> mockResponse = List.of(
                new GridScenarioResultDTO(1, 2.0, "P1–P5"),
                new GridScenarioResultDTO(10, 9.0, "P6–P13")
        );

        when(predictionService.predictGridScenarios(any(GridScenarioRequestDTO.class)))
                .thenReturn(mockResponse);

        mockMvc.perform(post("/api/ai/predict/scenarios")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Scenario predictions successful"))
                .andExpect(jsonPath("$.data[0].gridPosition").value(1))
                .andExpect(jsonPath("$.data[0].predictedPosition").value(2.0))
                .andExpect(jsonPath("$.data[0].predictedRange").value("P1–P5"))
                .andExpect(jsonPath("$.data[1].gridPosition").value(10))
                .andExpect(jsonPath("$.data[1].predictedPosition").value(9.0))
                .andExpect(jsonPath("$.data[1].predictedRange").value("P6–P13"));
    }

    @Test
    void predictScenarios_GridPositionOutOfRange_ReturnsBadRequest() throws Exception {
        // Arrange - 25 exceeds max (22); 1 and 10 (duplicated) are valid
        String invalidRequest = """
                {
                    "driverId": 1,
                    "raceId": 1,
                    "gridPositions": [1, 10, 10, 25]
                }
                """;

        // Act & Assert
        mockMvc.perform(post("/api/ai/predict/scenarios")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidRequest))
                .andExpect(status().isBadRequest());
    }

    @Test
    void predictScenarios_EmptyGridPositions_ReturnsBadRequest() throws Exception {
        String invalidRequest = """
                {
                    "driverId": 1,
                    "raceId": 1,
                    "gridPositions": []
                }
                """;

        mockMvc.perform(post("/api/ai/predict/scenarios")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidRequest))
                .andExpect(status().isBadRequest());
    }
}
