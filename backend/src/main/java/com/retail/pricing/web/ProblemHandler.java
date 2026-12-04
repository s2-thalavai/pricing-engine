package com.retail.pricing.web;

import com.retail.pricing.domain.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;
import java.util.Map;

@RestControllerAdvice
public class ProblemHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemHandler.class);

    private static final Map<String, Integer> DOMAIN_STATUS = Map.ofEntries(
            Map.entry("INVALID_STATE_TRANSITION", 409),
            Map.entry("VERSION_CONFLICT", 409),
            Map.entry("PERIOD_OVERLAP", 409),
            Map.entry("SOD_VIOLATION", 403),
            Map.entry("FORBIDDEN", 403),
            Map.entry("SCOPE_DENIED", 403),
            Map.entry("ZONE_UNKNOWN", 400),
            Map.entry("CR_HAS_BLOCKING_LINES", 422));

    private final ProblemWriter writer;

    public ProblemHandler(ProblemWriter writer) {
        this.writer = writer;
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ProblemDetail> api(ApiException e, HttpServletRequest req) {
        HttpHeaders h = new HttpHeaders();
        e.headers().forEach(h::add);
        return respond(e.status(), e.code(), e.title(), e.getMessage(), req, e.errors(), h);
    }

    @ExceptionHandler(DomainException.class)
    public ResponseEntity<ProblemDetail> domain(DomainException e, HttpServletRequest req) {
        int status = DOMAIN_STATUS.getOrDefault(e.code(), 422);
        return respond(status, e.code(), "Business rule violated", e.getMessage(), req, List.of(), null);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> invalid(MethodArgumentNotValidException e, HttpServletRequest req) {
        List<ApiException.FieldError> errs = e.getBindingResult().getFieldErrors().stream()
                .map(f -> new ApiException.FieldError(f.getField(), f.getCode(), f.getDefaultMessage())).toList();
        return respond(400, "VALIDATION_FAILED", "Validation failed", "Request body is invalid", req, errs, null);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class, MissingRequestHeaderException.class})
    public ResponseEntity<ProblemDetail> unreadable(Exception e, HttpServletRequest req) {
        int status = e instanceof MissingRequestHeaderException m && "If-Match".equals(m.getHeaderName()) ? 428 : 400;
        String code = status == 428 ? "PRECONDITION_REQUIRED" : "VALIDATION_FAILED";
        return respond(status, code, "Bad request", e.getMessage(), req, List.of(), null);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ProblemDetail> tooLarge(MaxUploadSizeExceededException e, HttpServletRequest req) {
        return respond(413, "FILE_TOO_LARGE", "File too large", e.getMessage(), req, List.of(), null);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ProblemDetail> media(HttpMediaTypeNotSupportedException e, HttpServletRequest req) {
        return respond(415, "UNSUPPORTED_MEDIA", "Unsupported media type", e.getMessage(), req, List.of(), null);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ProblemDetail> integrity(DataIntegrityViolationException e, HttpServletRequest req) {
        String msg = String.valueOf(e.getMostSpecificCause().getMessage());
        if (msg.contains("ex_price_no_overlap"))
            return respond(409, "PERIOD_OVERLAP", "Conflict", "A live price already covers this period (BR-01)", req, List.of(), null);
        if (msg.contains("SOD_VIOLATION"))
            return respond(403, "SOD_VIOLATION", "Forbidden", "The creator of a change request cannot approve it (BR-13)", req, List.of(), null);
        log.warn("Integrity violation", e);
        return respond(409, "CONFLICT", "Conflict", "The change conflicts with existing data", req, List.of(), null);
    }

    @ExceptionHandler({CannotGetJdbcConnectionException.class, DataAccessResourceFailureException.class})
    public ResponseEntity<ProblemDetail> unavailable(Exception e, HttpServletRequest req) {
        return respond(503, "SERVICE_UNAVAILABLE", "Service unavailable", "Database unavailable; try again shortly", req, List.of(), null);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ProblemDetail> noResource(NoResourceFoundException e, HttpServletRequest req) {
        return respond(404, "NOT_FOUND", "Not found", e.getMessage(), req, List.of(), null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> other(Exception e, HttpServletRequest req) {
        log.error("Unhandled error on {}", req.getRequestURI(), e);
        return respond(500, "INTERNAL_ERROR", "Internal error", "Unexpected error", req, List.of(), null);
    }

    private ResponseEntity<ProblemDetail> respond(int status, String code, String title, String detail, HttpServletRequest req,
                                                  List<ApiException.FieldError> errors, HttpHeaders headers) {
        ProblemDetail pd = writer.build(status, code, title, detail, req.getRequestURI(), errors);
        ResponseEntity.BodyBuilder b = ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (headers != null) b.headers(headers);
        return b.body(pd);
    }
}
