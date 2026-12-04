package com.retail.pricing.domain;

/** Business-rule violation carrying a stable error code (FRD §7). The web layer maps codes to HTTP status. */
public class DomainException extends RuntimeException {
    private final String code;

    public DomainException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
