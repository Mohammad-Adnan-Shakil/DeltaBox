package com.deltabox.backend.service;

import com.deltabox.backend.dto.DriverIntelligenceResponse;
import com.deltabox.backend.exception.MlServiceUnavailableException;
import com.deltabox.backend.exception.MlServiceErrorException;
import com.deltabox.backend.exception.PredictionInputNotFoundException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ML Service client for communicating with the Python Flask ML microservice.
 * This service provides HTTP-based communication with the ML prediction service,
 * replacing the legacy ProcessBuilder subprocess approach.
 */
@Service
public class MLClientService {

    private static final Logger log = LoggerFactory.getLogger(MLClientService.class);

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final String mlServiceUrl;

    public MLClientService(RestTemplate restTemplate, ObjectMapper objectMapper,
                           @Value("${ml.service.url}") String mlServiceUrl) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.mlServiceUrl = normalizeBaseUrl(mlServiceUrl);
        log.info("ML Client Service configured at: {}", mlServiceUrl);
    }

    private String normalizeBaseUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("ML service URL is not configured");
        }

        String trimmedUrl = rawUrl.trim();
        if (trimmedUrl.startsWith("http://") || trimmedUrl.startsWith("https://")) {
            return trimmedUrl;
        }

        return "http://" + trimmedUrl;
    }

    public Map<String, Object> predictV3(String driverCode, int season, int round, int gridPosition) {
        String url = mlServiceUrl + "/v3/predict";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("driver_code", driverCode);
        payload.put("season", season);
        payload.put("round", round);
        payload.put("grid_position", gridPosition);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<Map<String, Object>> request = new HttpEntity<>(payload, headers);

        try {
            ResponseEntity<Map> response = restTemplate.exchange(
                    url, HttpMethod.POST, request, Map.class);
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new MlServiceErrorException("ML service returned an empty or invalid response");
            }
            return response.getBody();
        } catch (HttpStatusCodeException ex) {
            if (ex.getStatusCode().value() == 404) {
                Map<String, Object> errorBody = parseErrorBody(ex);
                String error = String.valueOf(errorBody.getOrDefault("error", "ml_service_error"));
                if ("driver_not_found".equals(error) || "race_not_found".equals(error)) {
                    String message = String.valueOf(errorBody.getOrDefault("message", error));
                    throw new PredictionInputNotFoundException(error, message);
                }
            }
            if (ex.getStatusCode().value() == 503) {
                throw new MlServiceUnavailableException("ML service is unavailable", ex);
            }
            throw new MlServiceErrorException(
                    "ML service returned error: " + ex.getStatusCode(), ex);
        } catch (ResourceAccessException ex) {
            throw new MlServiceUnavailableException("ML service is unavailable", ex);
        }
    }

    private Map<String, Object> parseErrorBody(HttpStatusCodeException exception) {
        try {
            return objectMapper.readValue(exception.getResponseBodyAsString(), Map.class);
        } catch (Exception parseException) {
            log.warn("Could not parse ML service error response", parseException);
            return Map.of();
        }
    }

    public DriverIntelligenceResponse mapToIntelligenceResponse(Map<String, Object> response) {
        JsonNode json = objectMapper.valueToTree(response);
        return mapToIntelligenceResponse(json);
    }

    private DriverIntelligenceResponse mapToIntelligenceResponse(JsonNode json) {
        DriverIntelligenceResponse response = new DriverIntelligenceResponse();

        response.setDriverId(json.path("driver_id").asLong());
        response.setRfPrediction(json.path("rf_prediction").asDouble());
        response.setXgbPrediction(json.path("xgb_prediction").asDouble());
        response.setPredictedRange(json.has("predicted_range") ? json.path("predicted_range").asText() : null);

        // Map probability distribution
        if (json.has("probability_distribution") && json.get("probability_distribution").isArray()) {
            List<Map<String, Object>> probDist = new java.util.ArrayList<>();
            for (JsonNode item : json.get("probability_distribution")) {
                Map<String, Object> distItem = new LinkedHashMap<>();
                distItem.put("position", item.path("position").asInt());
                distItem.put("probability", item.path("probability").asDouble());
                probDist.add(distItem);
            }
            response.setProbabilityDistribution(probDist);
        }
        
        // Map performance breakdown
        if (json.has("performance_breakdown") && json.get("performance_breakdown").isObject()) {
            JsonNode breakdown = json.get("performance_breakdown");
            Map<String, Double> perfBreakdown = new LinkedHashMap<>();
            breakdown.fields().forEachRemaining(entry -> {
                perfBreakdown.put(entry.getKey(), entry.getValue().asDouble());
            });
            response.setPerformanceBreakdown(perfBreakdown);
        }
        
        // Map validated interval coverage
        if (json.has("interval") && json.get("interval").isObject()) {
            JsonNode interval = json.get("interval");
            if (interval.has("validated_coverage") && interval.get("validated_coverage").isNumber()) {
                response.setIntervalCoverage(interval.get("validated_coverage").asDouble());
            }
        }
        
        // Map top features
        if (json.has("top_features") && json.get("top_features").isArray()) {
            List<Map<String, Object>> topFeatures = new java.util.ArrayList<>();
            for (JsonNode feature : json.get("top_features")) {
                Map<String, Object> featureMap = new LinkedHashMap<>();
                featureMap.put("feature", feature.path("feature").asText());
                featureMap.put("importance", feature.path("importance").asDouble());
                topFeatures.add(featureMap);
            }
            response.setTopFeatures(topFeatures);
        }
        
        return response;
    }
}
