package com.deltabox.backend.ai.service;

import com.deltabox.backend.ai.dto.PredictionRequestDTO;
import com.deltabox.backend.ai.dto.PredictionResponseDTO;
import com.deltabox.backend.dto.DriverIntelligenceResponse;
import com.deltabox.backend.exception.PredictionInputInvalidException;
import com.deltabox.backend.exception.ResourceNotFoundException;
import com.deltabox.backend.model.Driver;
import com.deltabox.backend.model.Race;
import com.deltabox.backend.repository.DriverRepository;
import com.deltabox.backend.repository.RaceRepository;
import com.deltabox.backend.service.MLClientService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class PredictionServiceImpl implements PredictionService {

    private static final Logger log = LoggerFactory.getLogger(PredictionServiceImpl.class);

    private final MLClientService mlClientService;
    private final DriverRepository driverRepository;
    private final RaceRepository raceRepository;

    public PredictionServiceImpl(MLClientService mlClientService,
                                  DriverRepository driverRepository,
                                  RaceRepository raceRepository) {
        this.mlClientService = mlClientService;
        this.driverRepository = driverRepository;
        this.raceRepository = raceRepository;
    }

    @Override
    public PredictionResponseDTO predictRaceOutcome(PredictionRequestDTO request) {
        Long driverId = request.getDriverId();
        Integer gridPosition = request.getGridPosition();

        log.info("Predicting race outcome for driverId={}, gridPosition={}", driverId, gridPosition);

        // Fetch driver from DB
        Driver driver = driverRepository.findById(driverId)
                .orElseThrow(() -> new ResourceNotFoundException("Driver not found: " + driverId));

        // Fetch the target race (for circuit & season info)
        Race race = raceRepository.findById(request.getRaceId())
                .orElseThrow(() -> new ResourceNotFoundException("Race not found: " + request.getRaceId()));

        if (driver.getCode() == null || driver.getCode().isBlank()) {
            throw new PredictionInputInvalidException(
                    "Driver " + driverId + " has no code");
        }
        if (race.getSeason() == null || race.getRound() == null) {
            throw new PredictionInputInvalidException(
                    "Race " + request.getRaceId() + " has no season and round");
        }

        Map<String, Object> prediction = mlClientService.predictV3(
                driver.getCode(), race.getSeason(), race.getRound(), gridPosition);
        DriverIntelligenceResponse mlResponse = mlClientService.mapToIntelligenceResponse(prediction);
        boolean insufficientData = Boolean.TRUE.equals(prediction.get("insufficient_data"));

        // Map to PredictionResponseDTO with clamping to valid F1 position range
        PredictionResponseDTO response = new PredictionResponseDTO();
        double rfClamped = Math.max(1.0, Math.min(22.0, mlResponse.getRfPrediction()));
        double xgbClamped = Math.max(1.0, Math.min(22.0, mlResponse.getXgbPrediction()));
        double blended = (rfClamped + xgbClamped) / 2.0;
        response.setPredictedPosition(Math.round(Math.max(1.0, Math.min(22.0, blended))));
        response.setConfidence(mlResponse.getConfidence());
        response.setConfidenceLabel(mlResponse.getConfidenceLabel());
        response.setRfPrediction(rfClamped);
        response.setXgbPrediction(xgbClamped);
        response.setModelAgreement(Math.abs(mlResponse.getRfPrediction() - mlResponse.getXgbPrediction()) <= 2.0);
        response.setPredictedRange(mlResponse.getPredictedRange());
        response.setTrend(mlResponse.getTrend());
        response.setFinalInsight(mlResponse.getFinalInsight());
        response.setInsights(mlResponse.getInsights());
        response.setTopFeatures(mlResponse.getTopFeatures());
        response.setProbabilityDistribution(mlResponse.getProbabilityDistribution());
        response.setUncertaintyFactors(mlResponse.getUncertaintyFactors());
        response.setPerformanceBreakdown(mlResponse.getPerformanceBreakdown());
        response.setAppliedWeights(mlResponse.getAppliedWeights());
        response.setDivergence(mlResponse.getDivergence());
        response.setConfidenceReason(mlResponse.getConfidenceReason());
        response.setSimulationImpact(mlResponse.getSimulationImpact());
        response.setInsufficientData(insufficientData);

        log.info("Prediction complete: position={}, confidence={}, rf={}, xgb={}, insufficientData={}",
                 response.getPredictedPosition(), response.getConfidence(),
                 response.getRfPrediction(), response.getXgbPrediction(),
                 response.isInsufficientData());

        return response;
    }

}
