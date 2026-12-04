--liquibase formatted sql

--changeset pricing:001-extensions context:schema
CREATE EXTENSION IF NOT EXISTS btree_gist;
CREATE SCHEMA IF NOT EXISTS pricing;
--rollback DROP SCHEMA pricing CASCADE;

--changeset pricing:002-reference context:schema
CREATE TABLE pricing.currency (
    code         char(3) PRIMARY KEY,
    minor_units  smallint NOT NULL CHECK (minor_units BETWEEN 0 AND 4)
);
CREATE TABLE pricing.channel (code varchar(16) PRIMARY KEY);
CREATE TABLE pricing.price_zone (
    code      varchar(32) PRIMARY KEY,
    name      varchar(100) NOT NULL,
    country   char(2) NOT NULL,
    currency  char(3) NOT NULL REFERENCES pricing.currency(code),
    status    varchar(16) NOT NULL DEFAULT 'ACTIVE'
);
CREATE TABLE pricing.store_zone (
    store_id   varchar(32) NOT NULL,
    zone_code  varchar(32) NOT NULL REFERENCES pricing.price_zone(code),
    valid_from timestamptz NOT NULL,
    PRIMARY KEY (store_id, valid_from)
);
--rollback DROP TABLE pricing.store_zone, pricing.price_zone, pricing.channel, pricing.currency;

--changeset pricing:003-projections context:schema
CREATE TABLE pricing.item (
    sku            varchar(20) PRIMARY KEY CHECK (sku ~ '^[0-9A-Z-]{1,20}$'),
    gtin           varchar(14),
    name           varchar(200) NOT NULL,
    base_uom       varchar(4) NOT NULL DEFAULT 'EA',
    pack_size      varchar(40),
    category_path  varchar(200) NOT NULL,
    tax_inclusive  boolean NOT NULL DEFAULT true,
    status         varchar(16) NOT NULL DEFAULT 'ACTIVE'
);
CREATE INDEX ix_item_category ON pricing.item (category_path text_pattern_ops);
CREATE TABLE pricing.item_regulatory_price (
    sku        varchar(20) NOT NULL REFERENCES pricing.item(sku),
    country    char(2) NOT NULL,
    mrp        numeric(19,4),
    map_price  numeric(19,4),
    PRIMARY KEY (sku, country)
);
CREATE TABLE pricing.item_cost (
    sku        varchar(20) NOT NULL REFERENCES pricing.item(sku),
    valid_from timestamptz NOT NULL,
    cost       numeric(19,4) NOT NULL CHECK (cost >= 0),
    PRIMARY KEY (sku, valid_from)
);
CREATE TABLE pricing.competitor_price (
    sku           varchar(20) NOT NULL REFERENCES pricing.item(sku),
    zone_code     varchar(32) NOT NULL REFERENCES pricing.price_zone(code),
    median_amount numeric(19,4) NOT NULL,
    observed_at   timestamptz NOT NULL,
    PRIMARY KEY (sku, zone_code)
);
CREATE TABLE pricing.item_sales_13w (
    sku              varchar(20) NOT NULL REFERENCES pricing.item(sku),
    zone_code        varchar(32) NOT NULL REFERENCES pricing.price_zone(code),
    units            numeric(14,3) NOT NULL,
    snapshot_version varchar(20) NOT NULL,
    PRIMARY KEY (sku, zone_code)
);
CREATE TABLE pricing.category_elasticity (
    category_prefix varchar(200) NOT NULL,
    version         varchar(20) NOT NULL,
    coefficient     numeric(8,4) NOT NULL,
    PRIMARY KEY (category_prefix, version)
);
CREATE TABLE pricing.customer_account (
    account_id    varchar(32) PRIMARY KEY,
    name          varchar(200) NOT NULL,
    status        varchar(16) NOT NULL DEFAULT 'ACTIVE',
    credit_status varchar(16) NOT NULL DEFAULT 'OK'
);
--rollback DROP TABLE pricing.customer_account, pricing.category_elasticity, pricing.item_sales_13w, pricing.competitor_price, pricing.item_cost, pricing.item_regulatory_price, pricing.item;

--changeset pricing:004-pricing-core context:schema
CREATE TABLE pricing.price_list (
    id        bigserial PRIMARY KEY,
    code      varchar(40) NOT NULL UNIQUE,
    name      varchar(200) NOT NULL,
    type      varchar(16) NOT NULL CHECK (type IN ('LIST','CONTRACT','PROMO')),
    currency  char(3) NOT NULL REFERENCES pricing.currency(code),
    channel   varchar(16) NOT NULL CHECK (channel IN ('STORE','ECOM','APP','B2B','MARKETPLACE','ALL')),
    zone_code varchar(32) REFERENCES pricing.price_zone(code),
    country   char(2) NOT NULL,
    priority  smallint NOT NULL DEFAULT 100 CHECK (priority BETWEEN 1 AND 999),
    status    varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('DRAFT','ACTIVE','RETIRED'))
);
CREATE TABLE pricing.promo_event (
    id        varchar(32) PRIMARY KEY,
    name      varchar(200) NOT NULL,
    type      varchar(16) NOT NULL CHECK (type IN ('TPR','MARKDOWN','CLEARANCE')),
    starts_at timestamptz NOT NULL,
    ends_at   timestamptz NOT NULL
);
CREATE TABLE pricing.price (
    id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    price_list_id     bigint NOT NULL REFERENCES pricing.price_list(id),
    sku               varchar(20) NOT NULL REFERENCES pricing.item(sku),
    uom               varchar(4) NOT NULL DEFAULT 'EA',
    amount            numeric(19,4) NOT NULL CHECK (amount > 0),
    effective_from    timestamptz NOT NULL,
    effective_to      timestamptz,
    status            varchar(16) NOT NULL CHECK (status IN ('SCHEDULED','ACTIVE','EXPIRED','SUPERSEDED','CANCELLED')),
    tier_mode         varchar(16) CHECK (tier_mode IN ('VOLUME','GRADUATED')),
    promo_event_id    varchar(32) REFERENCES pricing.promo_event(id),
    promo_type        varchar(16),
    change_request_id varchar(20),
    cr_line_no        int,
    superseded_by     uuid,
    version           int NOT NULL DEFAULT 0,
    created_by        varchar(64) NOT NULL DEFAULT 'system',
    created_at        timestamptz NOT NULL DEFAULT now(),
    CHECK (effective_to IS NULL OR effective_to > effective_from),
    -- BR-01 / FR-011: no overlapping live prices for the same list, SKU and UoM
    CONSTRAINT ex_price_no_overlap EXCLUDE USING gist (
        price_list_id WITH =, sku WITH =, uom WITH =, tstzrange(effective_from, effective_to) WITH &&
    ) WHERE (status IN ('ACTIVE','SCHEDULED'))
);
CREATE INDEX ix_price_lookup ON pricing.price (sku, price_list_id, effective_from DESC) WHERE status IN ('SCHEDULED','ACTIVE');
CREATE INDEX ix_price_sku_uom ON pricing.price (sku, uom);
CREATE INDEX ix_price_activation ON pricing.price (effective_from) WHERE status = 'SCHEDULED';
CREATE INDEX ix_price_expiry ON pricing.price (effective_to) WHERE status = 'ACTIVE';
CREATE INDEX ix_price_cr ON pricing.price (change_request_id);
CREATE TABLE pricing.price_tier (
    price_id uuid NOT NULL REFERENCES pricing.price(id),
    min_qty  numeric(12,3) NOT NULL CHECK (min_qty >= 1),
    amount   numeric(19,4) CHECK (amount > 0),
    pct_off  numeric(7,4) CHECK (pct_off >= 0 AND pct_off < 100),
    PRIMARY KEY (price_id, min_qty),
    CHECK ((amount IS NULL) <> (pct_off IS NULL))
);
--rollback DROP TABLE pricing.price_tier, pricing.price, pricing.promo_event, pricing.price_list;

--changeset pricing:005-workflow context:schema
CREATE SEQUENCE pricing.change_request_seq START 1;
CREATE TABLE pricing.change_request (
    id                 varchar(20) PRIMARY KEY CHECK (id ~ '^CR-[0-9]{4}-[0-9]{2}-[0-9]{4}$'),
    title              varchar(200) NOT NULL,
    description        text,
    reason_code        varchar(20) NOT NULL CHECK (reason_code IN ('COST_CHANGE','COMPETITIVE','PROMO','MARKDOWN','CLEARANCE','CORRECTION','NEW_ITEM')),
    status             varchar(16) NOT NULL,
    line_count         int NOT NULL DEFAULT 0,
    avg_change_pct     numeric(9,2),
    max_abs_change_pct numeric(9,2),
    warn_count         int NOT NULL DEFAULT 0,
    block_count        int NOT NULL DEFAULT 0,
    required_approvals text[] NOT NULL DEFAULT '{}',
    approval_round     int NOT NULL DEFAULT 1,
    simulation_id      varchar(20),
    rollback_of        varchar(20) REFERENCES pricing.change_request(id),
    rolled_back_by     varchar(20),
    created_by         varchar(64) NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now(),
    submitted_at       timestamptz,
    updated_at         timestamptz NOT NULL DEFAULT now(),
    version            int NOT NULL DEFAULT 0
);
CREATE INDEX ix_cr_status ON pricing.change_request (status, created_at DESC);
CREATE TABLE pricing.change_request_line (
    cr_id             varchar(20) NOT NULL REFERENCES pricing.change_request(id),
    line_no           int NOT NULL,
    price_list_code   varchar(40) NOT NULL,
    sku               varchar(20) NOT NULL,
    uom               varchar(4) NOT NULL DEFAULT 'EA',
    amount            numeric(19,4),
    effective_from    timestamptz,
    effective_to      timestamptz,
    effective_now     boolean NOT NULL DEFAULT false,
    tier_mode         varchar(16),
    tiers             jsonb,
    promo_event_id    varchar(32),
    current_amount    numeric(19,4),
    change_pct        numeric(9,2),
    margin_pct        numeric(9,2),
    checks            jsonb NOT NULL DEFAULT '[]',
    worst_result      varchar(8) NOT NULL DEFAULT 'PASS',
    previous_price_id uuid,
    new_price_id      uuid,
    restore_none      boolean NOT NULL DEFAULT false,
    PRIMARY KEY (cr_id, line_no)
);
CREATE TABLE pricing.approval (
    id             bigserial PRIMARY KEY,
    cr_id          varchar(20) NOT NULL REFERENCES pricing.change_request(id),
    approver_group varchar(32) NOT NULL,
    decided_by     varchar(64) NOT NULL,
    decision       varchar(10) NOT NULL CHECK (decision IN ('APPROVED','REJECTED')),
    comment        text,
    decided_at     timestamptz NOT NULL DEFAULT now(),
    round          int NOT NULL DEFAULT 1,
    -- FR-034: one decision per group per round, and one person cannot sign twice in two roles
    UNIQUE (cr_id, round, approver_group),
    UNIQUE (cr_id, round, decided_by)
);
CREATE TABLE pricing.simulation_run (
    id           varchar(20) PRIMARY KEY,
    name         varchar(200),
    cr_id        varchar(20),
    scenario     jsonb NOT NULL,
    status       varchar(16) NOT NULL,
    progress_pct numeric(5,1) NOT NULL DEFAULT 0,
    summary      jsonb,
    cells        jsonb,
    inputs       jsonb,
    error        text,
    created_by   varchar(64) NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz
);
CREATE SEQUENCE pricing.simulation_seq START 7800;
CREATE TABLE pricing.upload_job (
    id           varchar(20) PRIMARY KEY,
    cr_id        varchar(20) NOT NULL REFERENCES pricing.change_request(id),
    file_name    varchar(255),
    status       varchar(16) NOT NULL,
    total        int NOT NULL DEFAULT 0,
    processed    int NOT NULL DEFAULT 0,
    pass_count   int NOT NULL DEFAULT 0,
    warn_count   int NOT NULL DEFAULT 0,
    block_count  int NOT NULL DEFAULT 0,
    error_csv    text,
    message      text,
    created_by   varchar(64) NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz
);
CREATE SEQUENCE pricing.upload_seq START 55100;
--rollback DROP TABLE pricing.upload_job, pricing.simulation_run, pricing.approval, pricing.change_request_line, pricing.change_request; DROP SEQUENCE pricing.change_request_seq, pricing.simulation_seq, pricing.upload_seq;

--changeset pricing:006-contracts context:schema
CREATE TABLE pricing.contract (
    id          varchar(20) PRIMARY KEY,
    account_id  varchar(32) NOT NULL REFERENCES pricing.customer_account(account_id),
    valid_from  date NOT NULL,
    valid_to    date NOT NULL,
    currency    char(3) NOT NULL REFERENCES pricing.currency(code),
    exclusive   boolean NOT NULL DEFAULT false,
    status      varchar(16) NOT NULL CHECK (status IN ('DRAFT','SUBMITTED','APPROVED','ACTIVE','SUSPENDED','EXPIRED')),
    version     int NOT NULL DEFAULT 0,
    created_by  varchar(64) NOT NULL,
    approved_by varchar(64),
    created_at  timestamptz NOT NULL DEFAULT now(),
    CHECK (valid_to >= valid_from)
);
CREATE INDEX ix_contract_account ON pricing.contract (account_id) WHERE status = 'ACTIVE';
CREATE TABLE pricing.contract_line (
    contract_id   varchar(20) NOT NULL REFERENCES pricing.contract(id),
    line_no       int NOT NULL,
    sku           varchar(20) REFERENCES pricing.item(sku),
    category_path varchar(200),
    method        varchar(20) NOT NULL CHECK (method IN ('FIXED','DISCOUNT_OFF_LIST','COST_PLUS')),
    value         numeric(19,4) NOT NULL CHECK (value >= 0),
    floor_amount  numeric(19,4),
    PRIMARY KEY (contract_id, line_no),
    CHECK ((sku IS NULL) <> (category_path IS NULL))
);
--rollback DROP TABLE pricing.contract_line, pricing.contract;

--changeset pricing:007-policy-history-integration context:schema
CREATE TABLE pricing.guardrail_policy (
    id             bigserial PRIMARY KEY,
    type           varchar(20) NOT NULL CHECK (type IN ('MIN_MARGIN','MAX_CHANGE','MRP_CEILING','MAP','COMPETITOR_INDEX','PRICE_ENDING')),
    scope_type     varchar(10) NOT NULL CHECK (scope_type IN ('GLOBAL','COUNTRY','CATEGORY','SKU')),
    scope_value    varchar(200),
    params         jsonb NOT NULL DEFAULT '{}',
    mode           varchar(40) NOT NULL,
    effective_from timestamptz NOT NULL,
    created_by     varchar(64) NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE pricing.app_setting (
    key   varchar(64) PRIMARY KEY,
    value jsonb NOT NULL
);
CREATE TABLE pricing.audit_log (
    id          bigserial PRIMARY KEY,
    at          timestamptz NOT NULL DEFAULT clock_timestamp(),
    actor       varchar(64) NOT NULL,
    action      varchar(32) NOT NULL,
    entity_type varchar(32) NOT NULL,
    entity_id   varchar(64) NOT NULL,
    cr_id       varchar(20),
    summary     text,
    before      jsonb,
    after       jsonb,
    client_ip   varchar(64),
    request_id  varchar(64),
    prev_hash   char(64),
    hash        char(64) NOT NULL
);
CREATE INDEX ix_audit_entity ON pricing.audit_log (entity_type, entity_id);
CREATE INDEX ix_audit_at ON pricing.audit_log (at DESC);
CREATE TABLE pricing.outbox (
    id            bigserial PRIMARY KEY,
    event_id      uuid NOT NULL DEFAULT gen_random_uuid(),
    event_type    varchar(64) NOT NULL,
    aggregate_key varchar(100) NOT NULL,
    zone_code     varchar(32),
    payload       jsonb NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    published_at  timestamptz,
    attempts      int NOT NULL DEFAULT 0,
    last_error    text
);
CREATE INDEX ix_outbox_unpublished ON pricing.outbox (created_at) WHERE published_at IS NULL;
CREATE INDEX ix_outbox_zone ON pricing.outbox (zone_code, id);
CREATE TABLE pricing.idempotency_key (
    idem_key        varchar(80) PRIMARY KEY,
    request_hash    char(64) NOT NULL,
    response_status int,
    response_body   text,
    created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE pricing.app_user (
    username       varchar(64) PRIMARY KEY,
    display_name   varchar(100) NOT NULL,
    title          varchar(100),
    roles          text[] NOT NULL,
    approver_groups text[] NOT NULL DEFAULT '{}',
    country_scope  text[] NOT NULL DEFAULT '{*}',
    category_scope text[] NOT NULL DEFAULT '{*}',
    last_login     timestamptz
);
--rollback DROP TABLE pricing.app_user, pricing.idempotency_key, pricing.outbox, pricing.audit_log, pricing.app_setting, pricing.guardrail_policy;
