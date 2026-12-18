package com.deltabox.backend.ai.service;

import com.deltabox.backend.ai.dto.GridScenarioRequestDTO;
import com.deltabox.backend.ai.dto.GridScenarioResultDTO;
import com.deltabox.backend.ai.dto.PredictionRequestDTO;
import com.deltabox.backend.ai.dto.PredictionResponseDTO;

import java.util.List;

public interface PredictionService {

    PredictionResponseDTO predictRaceOutcome(PredictionRequestDTO request);

    List<GridScenarioResultDTO> predictGridScenarios(GridScenarioRequestDTO request);
}
