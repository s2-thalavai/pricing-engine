package com.retail.pricing.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.retail.pricing.security.UserContext;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.UUID;

/** Builds RFC 9457 problem documents with the extra members required by FRD §7 (code, traceId, errors[]). */
@Component
public class ProblemWriter {

    private final ObjectMapper mapper;

    public ProblemWriter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public ProblemDetail build(int status, String code, String title, String detail, String instance, List<ApiException.FieldError> errors) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(status), detail);
        pd.setType(URI.create("https://api.retail.example/problems/" + code.toLowerCase().replace('_', '-')));
        pd.setTitle(title);
        if (instance != null) pd.setInstance(URI.create(instance));
        pd.setProperty("code", code);
        String rid = UserContext.requestId();
        pd.setProperty("traceId", rid != null ? rid.replace("-", "") : UUID.randomUUID().toString().replace("-", ""));
        if (errors != null && !errors.isEmpty()) pd.setProperty("errors", errors);
        return pd;
    }

    public void write(HttpServletResponse res, int status, String code, String title, String detail, String instance) throws IOException {
        res.setStatus(status);
        res.setContentType("application/problem+json");
        res.setCharacterEncoding("UTF-8");
        mapper.writeValue(res.getOutputStream(), build(status, code, title, detail, instance, List.of()));
    }
}
