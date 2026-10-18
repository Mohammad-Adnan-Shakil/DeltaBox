package com.deltabox.backend.service;

import com.deltabox.backend.exception.GlobalExceptionHandler;
import com.deltabox.backend.exception.MlServiceUnavailableException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;

class MLServiceAvailabilityTest {

    @Test
    void mlClientMapsConnectionFailureToUnavailableException() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(once(), requestTo("http://ml-service.test/predict"))
                .andRespond(withException(new java.net.SocketTimeoutException("timeout")));

        MLClientService client = new MLClientService(
                restTemplate, new ObjectMapper(), "http://ml-service.test");

        assertThrows(MlServiceUnavailableException.class,
                () -> client.predict(java.util.Map.of("driver_id", 1)));
        server.verify();
    }

    @Test
    void handlerReturnsServiceUnavailableResponse() {
        var response = new GlobalExceptionHandler().handleMlServiceUnavailable(
                new MlServiceUnavailableException("unavailable", new RuntimeException("timeout")));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertEquals("ml_service_unavailable", response.getBody().get("error"));
        assertEquals("The prediction service is waking up. Please try again in about a minute.",
                response.getBody().get("message"));
    }
}
