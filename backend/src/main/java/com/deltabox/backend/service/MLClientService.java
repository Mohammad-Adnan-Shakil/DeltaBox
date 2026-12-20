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
import org.springframework.web.util.UriComponentsBuilder;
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

    /**
     * Analyze telemetry for two drivers.
     * Calls GET /telemetry on the ML service.
     */
    public Map<String, Object> analyzeTelemetry(int year, String grandPrix, String sessionType, 
                                                  String driver1, String driver2) {
        try {
            // 📋 LOG INCOMING PARAMETERS
            log.info("📋 MLCLIENT: analyzeTelemetry() called with:");
            log.info("  year={}, grandPrix='{}', sessionType='{}', driver1='{}', driver2='{}'", 
                    year, grandPrix, sessionType, driver1, driver2);
            
            String url = UriComponentsBuilder.fromHttpUrl(mlServiceUrl + "/telemetry")
                    .queryParam("year", year)
                    .queryParam("grand_prix", grandPrix)
                    .queryParam("session_type", sessionType)
                    .queryParam("driver1", driver1)
                    .queryParam("driver2", driver2)
                    .build()
                    .encode()
                    .toUriString();
            
            // 🔗 LOG CONSTRUCTED URL (will show URL-encoded parameters)
            log.info("🔗 MLCLIENT: Constructed URL (note: parameters are URL-encoded in transit)");
            log.info("  Base URL: {}", mlServiceUrl + "/telemetry");
            log.info("  Full URL: {}", url);
            
            log.info("📤 MLCLIENT: Sending GET request to ML service...");
            ResponseEntity<Map> response = restTemplate.exchange(
                url,
                HttpMethod.GET,
                null,
                Map.class
            );
            
            // 📥 LOG RESPONSE STATUS
            log.info("📥 MLCLIENT: Received response status: {}", response.getStatusCode());
            
            if (!response.getStatusCode().is2xxSuccessful()) {
                log.error("❌ MLCLIENT: ML service returned error: {}", response.getStatusCode());
                throw new RuntimeException("ML service returned error: " + response.getStatusCode());
            }
            
            Map<String, Object> body = response.getBody();
            if (body == null) {
                log.error("❌ MLCLIENT: ML service returned empty response");
                throw new RuntimeException("ML service returned empty response");
            }
            
            // ✅ LOG SUCCESS
            int dataPoints = 0;
            if (body.containsKey("distance")) {
                Object distanceObj = body.get("distance");
                if (distanceObj instanceof java.util.List) {
                    dataPoints = ((java.util.List<?>) distanceObj).size();
                }
            }
            log.info("✅ MLCLIENT: Telemetry retrieved successfully - {} data points", dataPoints);
            
            return body;
            
        } catch (ResourceAccessException e) {
            throw new MlServiceUnavailableException("ML service is unavailable", e);
        } catch (Exception e) {
            log.error("❌ MLCLIENT: Error calling ML service telemetry endpoint", e);
            throw new RuntimeException("Failed to analyze telemetry: " + e.getMessage(), e);
        }
    }

    private DriverIntelligenceResponse mapToIntelligenceResponse(JsonNode json) {
        DriverIntelligenceResponse response = new DriverIntelligenceResponse();
        
        response.setDriverId(json.path("driver_id").asLong());
        response.setRfPrediction(json.path("rf_prediction").asDouble());
        response.setXgbPrediction(json.path("xgb_prediction").asDouble());
        response.setConfidence(json.path("confidence").asDouble());
        response.setConfidenceLabel(json.path("confidence_label").asText());
        response.setSimulationImpact(json.path("simulation_impact").asText());
        response.setFinalInsight(json.path("final_insight").asText());
        response.setPredictedRange(json.has("predicted_range") ? json.path("predicted_range").asText() : null);
        response.setTrend(json.has("trend") ? json.path("trend").asText() : null);
        
        // Map uncertainty factors
        if (json.has("uncertainty_factors") && json.get("uncertainty_factors").isArray()) {
            List<String> uncertaintyFactors = new java.util.ArrayList<>();
            for (JsonNode factor : json.get("uncertainty_factors")) {
                uncertaintyFactors.add(factor.asText());
            }
            response.setUncertaintyFactors(uncertaintyFactors);
        }
        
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
        
        // Map applied weights
        if (json.has("applied_weights") && json.get("applied_weights").isObject()) {
            JsonNode weights = json.get("applied_weights");
            Map<String, Double> appliedWeights = new LinkedHashMap<>();
            weights.fields().forEachRemaining(entry -> {
                appliedWeights.put(entry.getKey(), entry.getValue().asDouble());
            });
            response.setAppliedWeights(appliedWeights);
        }
        
        // Map insights
        if (json.has("insights") && json.get("insights").isArray()) {
            List<String> insights = new java.util.ArrayList<>();
            for (JsonNode insight : json.get("insights")) {
                insights.add(insight.asText());
            }
            response.setInsights(insights);
        }
        
        // Map divergence
        if (json.has("divergence") && json.get("divergence").isObject()) {
            JsonNode divergence = json.get("divergence");
            Map<String, Object> divergenceMap = new LinkedHashMap<>();
            divergence.fields().forEachRemaining(entry -> {
                if (entry.getValue().isDouble() || entry.getValue().isInt()) {
                    divergenceMap.put(entry.getKey(), entry.getValue().asDouble());
                } else {
                    divergenceMap.put(entry.getKey(), entry.getValue().asText());
                }
            });
            response.setDivergence(divergenceMap);
        }
        
        // Map confidence reason
        if (json.has("confidence_reason") && json.get("confidence_reason").isTextual()) {
            response.setConfidenceReason(json.get("confidence_reason").asText());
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
                featureMap.put("explanation", feature.path("explanation").asText());
                topFeatures.add(featureMap);
            }
            response.setTopFeatures(topFeatures);
        }
        
        return response;
    }
}
