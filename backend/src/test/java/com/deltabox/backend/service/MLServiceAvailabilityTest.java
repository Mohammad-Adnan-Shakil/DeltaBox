package com.deltabox.backend.service;

import com.deltabox.backend.exception.GlobalExceptionHandler;
import com.deltabox.backend.exception.MlServiceErrorException;
import com.deltabox.backend.exception.PredictionInputNotFoundException;
import com.deltabox.backend.exception.MlServiceUnavailableException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;

class MLServiceAvailabilityTest {

    private RestTemplate restTemplateWithToken() {
        RestTemplate restTemplate = new RestTemplate();
        ClientHttpRequestInterceptor interceptor = (request, body, execution) -> {
            request.getHeaders().set("X-Internal-Token", "test-token");
            return execution.execute(request, body);
        };
        restTemplate.getInterceptors().add(interceptor);
        return restTemplate;
    }

    private MLClientService clientFor(RestTemplate restTemplate) {
        return new MLClientService(restTemplate, new ObjectMapper(), "http://ml-service.test");
    }

    @Test
    void predictV3SendsRequestBodyAndInternalToken() {
        RestTemplate restTemplate = restTemplateWithToken();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(once(), requestTo("http://ml-service.test/v3/predict"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Internal-Token", "test-token"))
                .andExpect(content().json("""
                        {"driver_code":"HAM","season":2026,"round":18,"grid_position":22}
                        """))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        clientFor(restTemplate).predictV3("HAM", 2026, 18, 22);
        server.verify();
    }

    @Test
    void predictV3MapsNotFoundResponse() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(once(), requestTo("http://ml-service.test/v3/predict"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":\"driver_not_found\",\"message\":\"unknown driver\"}"));

        var exception = assertThrows(PredictionInputNotFoundException.class,
                () -> clientFor(restTemplate).predictV3("ZZZ", 2026, 18, 3));
        assertEquals("driver_not_found", exception.getErrorCode());
        server.verify();
    }

    @Test
    void predictV3MapsUnavailableResponse() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(once(), requestTo("http://ml-service.test/v3/predict"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        assertThrows(MlServiceUnavailableException.class,
                () -> clientFor(restTemplate).predictV3("HAM", 2026, 18, 3));
        server.verify();
    }

    @Test
    void predictV3MapsUnexpectedResponseToGatewayError() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(once(), requestTo("http://ml-service.test/v3/predict"))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertThrows(MlServiceErrorException.class,
                () -> clientFor(restTemplate).predictV3("HAM", 2026, 18, 3));
        server.verify();
    }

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
