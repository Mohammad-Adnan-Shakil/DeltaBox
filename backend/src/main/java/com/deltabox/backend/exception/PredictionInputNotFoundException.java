package com.deltabox.backend.exception;

public class PredictionInputNotFoundException extends RuntimeException {

    private final String errorCode;

    public PredictionInputNotFoundException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
