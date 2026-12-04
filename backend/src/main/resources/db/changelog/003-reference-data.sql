--liquibase formatted sql

--changeset pricing:020-reference context:reference
INSERT INTO pricing.currency VALUES ('INR',2),('USD',2),('EUR',2),('GBP',2),('JPY',0),('KWD',3);
INSERT INTO pricing.channel VALUES ('STORE'),('ECOM'),('APP'),('B2B'),('MARKETPLACE');

INSERT INTO pricing.app_setting VALUES
 ('approval.matrix', '{"autoMaxPct":5,"autoMaxLines":500,"pmMaxPct":20,"pmMaxLines":10000}'),
 ('approval.slaHours', '24'),
 ('storeOverride.maxPct', '{"IN":50}'),
 ('cache.ttl', '{"l1Seconds":30,"l2Seconds":600}');

-- Default guardrails (FRD §9). Most specific scope wins.
INSERT INTO pricing.guardrail_policy (type, scope_type, scope_value, params, mode, effective_from, created_by) VALUES
 ('MRP_CEILING',      'COUNTRY',  'IN',             '{}',                                   'BLOCK',             '2026-01-01T00:00:00+05:30', 'system'),
 ('MIN_MARGIN',       'CATEGORY', 'GROCERY',        '{"minPct":8}',                         'BLOCK (WARN for markdown)', '2026-01-01T00:00:00+05:30', 'system'),
 ('MIN_MARGIN',       'CATEGORY', 'HOME/HOME-CARE', '{"minPct":12}',                        'BLOCK',             '2026-01-01T00:00:00+05:30', 'system'),
 ('MIN_MARGIN',       'CATEGORY', 'ELECTRONICS',    '{"minPct":6}',                         'BLOCK',             '2026-01-01T00:00:00+05:30', 'system'),
 ('MIN_MARGIN',       'CATEGORY', 'APPAREL',        '{"minPct":35}',                        'BLOCK',             '2026-01-01T00:00:00+05:30', 'system'),
 ('MAX_CHANGE',       'GLOBAL',   NULL,             '{"warnPct":20,"blockPct":50}',         'WARN / BLOCK',      '2026-01-01T00:00:00+05:30', 'system'),
 ('COMPETITOR_INDEX', 'GLOBAL',   NULL,             '{"low":95,"high":105}',                'WARN',              '2026-01-01T00:00:00+05:30', 'system'),
 ('MAP',              'COUNTRY',  'US',             '{}',                                   'WARN',              '2026-01-01T00:00:00+05:30', 'system'),
 ('PRICE_ENDING',     'COUNTRY',  'IN',             '{"style":"WHOLE","minAmount":100}',    'SUGGEST',           '2026-01-01T00:00:00+05:30', 'system'),
 ('PRICE_ENDING',     'COUNTRY',  'US',             '{"style":"DOT_99"}',                   'SUGGEST',           '2026-01-01T00:00:00+05:30', 'system');

-- Development users. In production roles come from IdP groups (FR-081); this table mirrors them for local runs.
INSERT INTO pricing.app_user (username, display_name, title, roles, approver_groups, country_scope, category_scope) VALUES
 ('anita.k',    'Anita K',    'Pricing Analyst',           '{pricing.analyst}',                     '{}',                    '{IN}',  '{GROCERY,HOME}'),
 ('priya.n',    'Priya N',    'Pricing Manager',           '{pricing.analyst,pricing.approver}',    '{PRICING_MANAGER}',     '{IN}',  '{*}'),
 ('farhan.c',   'Farhan C',   'Finance Controller',        '{pricing.approver}',                    '{FINANCE_CONTROLLER}',  '{*}',   '{*}'),
 ('vikram.s',   'Vikram S',   'Contract Manager',          '{pricing.contract.manager}',            '{}',                    '{IN}',  '{*}'),
 ('meera.f',    'Meera F',    'Auditor',                   '{pricing.auditor}',                     '{}',                    '{*}',   '{*}'),
 ('admin.ravi', 'Ravi (Admin)', 'Pricing Administrator',   '{pricing.admin,pricing.analyst,pricing.ops}', '{}',              '{*}',   '{*}');
--rollback DELETE FROM pricing.app_user; DELETE FROM pricing.guardrail_policy; DELETE FROM pricing.app_setting; DELETE FROM pricing.channel; DELETE FROM pricing.currency;
