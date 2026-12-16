package com.demo.upimesh.mesh.web;

import com.demo.upimesh.mesh.bank.BankClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;

import java.util.LinkedHashMap;
import java.util.Map;

/** Same JSON error shape as payment-service: {"error": code, "message": text}. */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> invalid(MethodArgumentNotValidException e) {
        Map<String, String> fields = new LinkedHashMap<>();
        e.getBindingResult().getFieldErrors().forEach(f -> fields.putIfAbsent(f.getField(), f.getDefaultMessage()));
        String first = fields.entrySet().stream().findFirst()
                .map(f -> f.getKey() + ": " + f.getValue()).orElse("Invalid request");
        return ResponseEntity.badRequest().body(Map.of("error", "validation_failed", "message", first, "fields", fields));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(Map.of(
                "error", "malformed_json", "message", "Request body is not valid JSON for this endpoint."));
    }

    /** payment-service down or refusing: the simulator cannot do its job, say so plainly. */
    @ExceptionHandler({RestClientException.class, BankClient.BankUnavailableException.class})
    public ResponseEntity<Map<String, Object>> bankUnavailable(RuntimeException e) {
        log.warn("payment-service call failed: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of(
                "error", "bank_unavailable", "message", "payment-service did not answer. Try again in a moment."));
    }
}
