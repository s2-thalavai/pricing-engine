package com.retail.pricing.web;

import java.util.List;
import java.util.Map;

/** An error that maps 1:1 to an RFC 9457 problem response (FRD §7). */
public class ApiException extends RuntimeException {

    public record FieldError(String field, String code, String message) {}

    private final int status;
    private final String code;
    private final String title;
    private final List<FieldError> errors;
    private final Map<String, String> headers;

    public ApiException(int status, String code, String title, String detail) {
        this(status, code, title, detail, List.of(), Map.of());
    }

    public ApiException(int status, String code, String title, String detail, List<FieldError> errors, Map<String, String> headers) {
        super(detail);
        this.status = status;
        this.code = code;
        this.title = title;
        this.errors = errors;
        this.headers = headers;
    }

    public static ApiException badRequest(String detail, List<FieldError> errors) {
        return new ApiException(400, "VALIDATION_FAILED", "Validation failed", detail, errors, Map.of());
    }

    public static ApiException badRequest(String code, String detail) {
        return new ApiException(400, code, "Bad request", detail);
    }

    public static ApiException notFound(String what) {
        return new ApiException(404, "NOT_FOUND", "Not found", what + " not found");
    }

    public static ApiException forbidden(String detail) {
        return new ApiException(403, "FORBIDDEN", "Forbidden", detail);
    }

    public static ApiException unauthorized() {
        return new ApiException(401, "UNAUTHENTICATED", "Authentication required", "No authenticated user");
    }

    public static ApiException conflict(String code, String detail) {
        return new ApiException(409, code, "Conflict", detail);
    }

    public static ApiException unprocessable(String code, String detail) {
        return new ApiException(422, code, "Unprocessable request", detail);
    }

    public int status() { return status; }
    public String code() { return code; }
    public String title() { return title; }
    public List<FieldError> errors() { return errors; }
    public Map<String, String> headers() { return headers; }
}
