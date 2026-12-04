package com.retail.pricing.domain.resolution;

import com.retail.pricing.domain.model.Model.ContractLineView;
import com.retail.pricing.domain.model.Model.ItemInfo;
import com.retail.pricing.domain.model.Model.PriceRecord;
import com.retail.pricing.domain.model.Model.ZoneInfo;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Read port used by the resolver. Production implementation: JDBC on the read replica behind a Caffeine cache
 * (ADR-005). Tests use an in-memory implementation.
 */
public interface PriceBook {

    Optional<ZoneInfo> zone(String zoneCode);

    Optional<String> zoneOfStore(String storeId, Instant asOf);

    Optional<ItemInfo> item(String sku);

    /** Every non-draft price (SCHEDULED, ACTIVE, EXPIRED, SUPERSEDED) for the SKU/UoM across all price lists. */
    List<PriceRecord> prices(String sku, String uom);

    /** Contract lines of the account in any non-draft state; the resolver filters by validity at asOf. */
    List<ContractLineView> contractLines(String accountId);

    boolean accountExists(String accountId);

    Optional<BigDecimal> cost(String sku, Instant asOf);

    /** Lowest price applied in the 30 days before {@code reductionStart} (Omnibus, BR-11). */
    Optional<BigDecimal> lowestPrior30d(String sku, String zone, String channel, Instant reductionStart);
}
