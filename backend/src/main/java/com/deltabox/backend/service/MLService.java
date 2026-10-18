package com.deltabox.backend.service;

import com.deltabox.backend.dto.DriverIntelligenceResponse;
import com.deltabox.backend.dto.DriverComparisonResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.ResourceAccessException;
import com.deltabox.backend.exception.MlServiceUnavailableException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ML Service client for communicating with the Python Flask ML microservice.
 * Replaces ProcessBuilder subprocess calls with HTTP REST API calls.
 */
@Service
public class MLService {

    private static final Logger log = LoggerFactory.getLogger(MLService.class);

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final String mlServiceUrl;

    public MLService(RestTemplate restTemplate, ObjectMapper objectMapper,
                     @Value("${ml.service.url}") String mlServiceUrl) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.mlServiceUrl = mlServiceUrl;
        log.info("ML Service configured at: {}", mlServiceUrl);
    }

    public DriverIntelligenceResponse predict(Map<String, Object> payload) {
        try {
            String url = mlServiceUrl + "/predict";
            
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            
            HttpEntity<Map<String, Object>> request = new HttpEntity<>(payload, headers);
            
            log.info("Calling ML service at: {}", url);
            ResponseEntity<JsonNode> response = restTemplate.exchange(
                url,
                HttpMethod.POST,
                request,
                JsonNode.class
            );
            
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new RuntimeException("ML service returned error: " + response.getStatusCode());
            }
            
            JsonNode body = response.getBody();
            if (body == null) {
                throw new RuntimeException("ML service returned empty response");
            }
            
            return mapToResponse(body);
            
        } catch (ResourceAccessException e) {
            throw new MlServiceUnavailableException("ML service is unavailable", e);
        } catch (Exception e) {
            log.error("Error calling ML service", e);
            throw new RuntimeException("Failed to get ML prediction: " + e.getMessage(), e);
        }
    }

    private DriverIntelligenceResponse mapToResponse(JsonNode json) {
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

    public DriverComparisonResponse compare(Map<String, Object> payload) {
        try {
            String url = mlServiceUrl + "/compare";
            
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            
            HttpEntity<Map<String, Object>> request = new HttpEntity<>(payload, headers);
            
            log.info("Calling ML service compare endpoint at: {}", url);
            ResponseEntity<JsonNode> response = restTemplate.exchange(
                url,
                HttpMethod.POST,
                request,
                JsonNode.class
            );
            
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new RuntimeException("ML service returned error: " + response.getStatusCode());
            }
            
            JsonNode json = response.getBody();
            DriverComparisonResponse comparisonResponse = new DriverComparisonResponse();
            
            // Map driverA
            if (json.has("driverA") && json.get("driverA").isObject()) {
                JsonNode driverA = json.get("driverA");
                DriverComparisonResponse.DriverComparison driverAData = new DriverComparisonResponse.DriverComparison();
                driverAData.setName(driverA.path("name").asText());
                driverAData.setRange(driverA.path("range").asText());
                driverAData.setConfidence(driverA.path("confidence").asDouble());
                driverAData.setWinProbability(driverA.path("winProbability").asDouble());
                
                if (driverA.has("insights") && driverA.get("insights").isArray()) {
                    List<String> insights = new java.util.ArrayList<>();
                    for (JsonNode insight : driverA.get("insights")) {
                        insights.add(insight.asText());
                    }
                    driverAData.setInsights(insights);
                }
                comparisonResponse.setDriverA(driverAData);
            }
            
            // Map driverB
            if (json.has("driverB") && json.get("driverB").isObject()) {
                JsonNode driverB = json.get("driverB");
                DriverComparisonResponse.DriverComparison driverBData = new DriverComparisonResponse.DriverComparison();
                driverBData.setName(driverB.path("name").asText());
                driverBData.setRange(driverB.path("range").asText());
                driverBData.setConfidence(driverB.path("confidence").asDouble());
                driverBData.setWinProbability(driverB.path("winProbability").asDouble());
                
                if (driverB.has("insights") && driverB.get("insights").isArray()) {
                    List<String> insights = new java.util.ArrayList<>();
                    for (JsonNode insight : driverB.get("insights")) {
                        insights.add(insight.asText());
                    }
                    driverBData.setInsights(insights);
                }
                comparisonResponse.setDriverB(driverBData);
            }
            
            // Map winner
            if (json.has("winner") && json.get("winner").isTextual()) {
                comparisonResponse.setWinner(json.get("winner").asText());
            }
            
            // Map low confidence warning
            if (json.has("lowConfidenceWarning") && json.get("lowConfidenceWarning").isTextual()) {
                comparisonResponse.setLowConfidenceWarning(json.get("lowConfidenceWarning").asText());
            }
            
            return comparisonResponse;
            
        } catch (ResourceAccessException e) {
            throw new MlServiceUnavailableException("ML service is unavailable", e);
        } catch (Exception e) {
            log.error("Error calling ML service compare endpoint", e);
            throw new RuntimeException("Failed to get comparison from ML service: " + e.getMessage(), e);
        }
    }
}
