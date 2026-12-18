package com.deltabox.backend.service;

import com.deltabox.backend.dto.DriverIntelligenceResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MLClientServiceIntervalMappingTest {

    private MLClientService client() {
        return new MLClientService(new RestTemplate(), new ObjectMapper(), "http://ml-service.test");
    }

    @Test
    void mapsValidatedCoverageFromIntervalObject() {
        Map<String, Object> mlResponse = Map.of(
                "rf_prediction", 4.4,
                "xgb_prediction", 9.0,
                "interval", Map.of(
                        "low", 1,
                        "high", 8,
                        "coverage_target", 0.8,
                        "validated_coverage", 0.8818,
                        "method", "empirical held-out residuals"
                )
        );

        DriverIntelligenceResponse response = client().mapToIntelligenceResponse(mlResponse);

        assertEquals(0.8818, response.getIntervalCoverage(), 0.0001);
    }

    @Test
    void leavesIntervalCoverageNullWhenIntervalMissing() {
        Map<String, Object> mlResponse = Map.of(
                "rf_prediction", 4.4,
                "xgb_prediction", 9.0
        );

        DriverIntelligenceResponse response = client().mapToIntelligenceResponse(mlResponse);

        assertNull(response.getIntervalCoverage());
    }
}
