package com.deltabox.backend.exception;

public class MlServiceErrorException extends RuntimeException {

    public MlServiceErrorException(String message, Throwable cause) {
        super(message, cause);
    }

    public MlServiceErrorException(String message) {
        super(message);
    }
}
