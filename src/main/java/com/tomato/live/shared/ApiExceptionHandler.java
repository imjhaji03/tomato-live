package com.tomato.live.shared;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    void disconnected() {
        // A streaming response is already closed or unusable; no body can be written.
    }

    @ExceptionHandler(Exception.class)
    ProblemDetail handle(Exception exception) {
        HttpStatusCode status = exception instanceof ErrorResponse error
                ? error.getStatusCode() : HttpStatus.INTERNAL_SERVER_ERROR;
        if (status.is5xxServerError()) {
            log.error("Request failed with {}", exception.getClass().getSimpleName());
        }
        return problem(status);
    }

    public static ProblemDetail problem(HttpStatusCode status) {
        var body = ProblemDetail.forStatus(status);
        body.setProperty(CorrelationIdFilter.KEY, MDC.get(CorrelationIdFilter.KEY));
        return body;
    }
}
