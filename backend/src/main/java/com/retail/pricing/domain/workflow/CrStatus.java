package com.retail.pricing.domain.workflow;

import com.retail.pricing.domain.DomainException;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** Change-request state machine, FRD §8.1. */
public enum CrStatus {
    DRAFT, SUBMITTED, APPROVED, REJECTED, SCHEDULED, PUBLISHED, CANCELLED, ROLLED_BACK;

    private static final Map<CrStatus, Set<CrStatus>> ALLOWED = Map.of(
            DRAFT, EnumSet.of(SUBMITTED, SCHEDULED),
            SUBMITTED, EnumSet.of(APPROVED, REJECTED, DRAFT),
            REJECTED, EnumSet.of(DRAFT),
            APPROVED, EnumSet.of(SCHEDULED),
            SCHEDULED, EnumSet.of(PUBLISHED, CANCELLED),
            PUBLISHED, EnumSet.of(ROLLED_BACK),
            CANCELLED, EnumSet.noneOf(CrStatus.class),
            ROLLED_BACK, EnumSet.noneOf(CrStatus.class));

    public boolean canTransitionTo(CrStatus to) {
        return ALLOWED.get(this).contains(to);
    }

    /** @throws DomainException INVALID_STATE_TRANSITION (E-09) */
    public void requireTransition(CrStatus to) {
        if (!canTransitionTo(to))
            throw new DomainException("INVALID_STATE_TRANSITION", "Cannot move a change request from " + this + " to " + to);
    }

    public boolean editable() {
        return this == DRAFT;
    }
}
