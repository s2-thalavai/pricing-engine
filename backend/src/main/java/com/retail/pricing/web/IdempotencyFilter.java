package com.retail.pricing.web;

import com.retail.pricing.repo.JobRepository;
import com.retail.pricing.security.UserContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * E-07 / E-08: a POST carrying {@code Idempotency-Key} is executed once. A retry with the same key and payload
 * gets the stored response; the same key with a different payload gets 422 IDEMPOTENCY_KEY_REUSED. Keys are
 * scoped per user and purged after 24 h. Multipart uploads are keyed on size rather than body hash.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class IdempotencyFilter extends OncePerRequestFilter {

    private final JobRepository jobs;
    private final ProblemWriter problems;

    public IdempotencyFilter(JobRepository jobs, ProblemWriter problems) {
        this.jobs = jobs;
        this.problems = problems;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String key = request.getHeader("Idempotency-Key");
        return !"POST".equals(request.getMethod()) || key == null || key.isBlank() || !request.getRequestURI().startsWith("/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String key = UserContext.actorOrSystem() + ":" + req.getHeader("Idempotency-Key").trim();
        boolean multipart = req.getContentType() != null && req.getContentType().startsWith("multipart/");
        HttpServletRequest effective = req;
        String material;
        if (multipart) {
            material = req.getRequestURI() + "|" + req.getContentLengthLong();
        } else {
            byte[] body = req.getInputStream().readAllBytes();
            effective = new CachedBody(req, body);
            material = req.getRequestURI() + "|" + new String(body, StandardCharsets.UTF_8);
        }
        String hash = sha256(material);
        if (!jobs.claimKey(key, hash)) {
            var row = jobs.key(key).orElse(null);
            if (row == null) {
                problems.write(res, 409, "REQUEST_IN_PROGRESS", "Conflict", "Retry shortly", req.getRequestURI());
            } else if (!row.requestHash().equals(hash)) {
                problems.write(res, 422, "IDEMPOTENCY_KEY_REUSED", "Idempotency key reused", "This Idempotency-Key was used with a different payload (E-08)", req.getRequestURI());
            } else if (row.status() == null) {
                problems.write(res, 409, "REQUEST_IN_PROGRESS", "Conflict", "The original request is still being processed", req.getRequestURI());
            } else {
                res.setStatus(row.status());
                res.setHeader("Idempotent-Replayed", "true");
                res.setContentType(row.status() >= 400 ? "application/problem+json" : "application/json");
                res.setCharacterEncoding("UTF-8");
                if (row.body() != null) res.getOutputStream().write(row.body().getBytes(StandardCharsets.UTF_8));
            }
            return;
        }
        ContentCachingResponseWrapper wrapped = new ContentCachingResponseWrapper(res);
        try {
            chain.doFilter(effective, wrapped);
            int status = wrapped.getStatus();
            if (status < 500) jobs.storeResponse(key, status, new String(wrapped.getContentAsByteArray(), StandardCharsets.UTF_8));
            else jobs.releaseKey(key);
        } catch (IOException | ServletException | RuntimeException e) {
            jobs.releaseKey(key);
            throw e;
        } finally {
            wrapped.copyBodyToResponse();
        }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Request wrapper that serves a body already read into memory. */
    private static final class CachedBody extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBody(HttpServletRequest req, byte[] body) {
            super(req);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public boolean isFinished() { return in.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener l) { throw new UnsupportedOperationException(); }
                @Override public int read() { return in.read(); }
                @Override public int read(byte[] b, int off, int len) { return in.read(b, off, len); }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
