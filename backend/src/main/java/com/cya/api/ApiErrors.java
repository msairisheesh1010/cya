package com.cya.api;

import com.cya.search.MeiliHttp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Every API error as application/problem+json (RFC 9457). */
@RestControllerAdvice(basePackages = "com.cya.api")
public class ApiErrors {

    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(ApiException.class)
    ProblemDetail api(ApiException e) {
        return ProblemDetail.forStatusAndDetail(e.status(), e.getMessage());
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, HttpMessageNotReadableException.class})
    ProblemDetail badInput(Exception e) {
        String detail = e instanceof MethodArgumentTypeMismatchException m
                ? "Invalid value '" + m.getValue() + "' for '" + m.getName() + "'"
                : "Malformed request body";
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail);
    }

    @ExceptionHandler(MeiliHttp.MeiliException.class)
    ProblemDetail search(MeiliHttp.MeiliException e) {
        log.warn("search unavailable error={}", e.getMessage());
        var p = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Search is temporarily unavailable");
        p.setProperty("code", e.code());
        return p;
    }
}
