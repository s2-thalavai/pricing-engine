package com.retail.pricing.domain;

/** Small shared value enums. Kept in one file for readability; each is a top-level public type via nesting. */
public final class Enums {
    private Enums() {}

    /** FR-002. */
    public enum Channel { STORE, ECOM, APP, B2B, MARKETPLACE }

    public enum PriceSource {
        LIST(1), TIER(2), PROMO(3), CONTRACT(4);
        /** Tie-break rank (BR-02): CONTRACT > PROMO > TIER > LIST. */
        public final int rank;
        PriceSource(int rank) { this.rank = rank; }
    }

    /** FR-004. */
    public enum ListType { LIST, CONTRACT, PROMO }

    /** BR-03. */
    public enum TierMode { VOLUME, GRADUATED }

    /** BR-04. */
    public enum ContractMethod { FIXED, DISCOUNT_OFF_LIST, COST_PLUS }

    public enum Outcome { WON, LOST_HIGHER, EXCLUSIVE_OVERRIDE, NOT_ELIGIBLE }

    public enum LineStatus { OK, PRICE_NOT_FOUND, SKU_UNKNOWN }

    public enum Uom { EA, CS, KG, L, PK }
}
