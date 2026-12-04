package com.retail.pricing.domain.resolution;

import com.retail.pricing.domain.Enums.Channel;
import com.retail.pricing.domain.Enums.LineStatus;
import com.retail.pricing.domain.Enums.Outcome;
import com.retail.pricing.domain.Enums.PriceSource;
import com.retail.pricing.domain.Money;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class ResolutionTypes {
    private ResolutionTypes() {}

    /** Resolution context (FR-050). {@code zone} is already derived from storeId when one was given. */
    public record ResolveContext(String zone, Channel channel, String accountId, Instant asOf, boolean explain) {}

    public record PriceLineRequest(String lineId, String sku, String uom, BigDecimal qty) {}

    /** A candidate price and why it won or lost (FR-054). */
    public record Candidate(PriceSource source, BigDecimal amount, Outcome outcome, String reason) {
        public Candidate withOutcome(Outcome o) { return new Candidate(source, amount, o, reason); }
    }

    /** FR-053 line result. Null fields are omitted from JSON. */
    public record ResolvedLine(String lineId, LineStatus status, String sku, String uom, BigDecimal qty,
                               Money unitPrice, Money extendedPrice, Money basePrice, Boolean taxInclusive,
                               PriceSource priceSource, UUID priceRecordId, Integer priceRecordVersion,
                               String contractId, String promoEventId, Money lowestPrior30d,
                               List<String> warnings, List<Candidate> explain, List<String> trace) {

        public static ResolvedLine notFound(String lineId, String sku, LineStatus status, List<String> warnings, List<String> trace) {
            return new ResolvedLine(lineId, status, sku, null, null, null, null, null, null, null, null, null,
                    null, null, null, warnings, null, trace);
        }
    }
}
