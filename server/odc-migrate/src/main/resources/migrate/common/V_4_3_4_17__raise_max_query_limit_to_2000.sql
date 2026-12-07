-- data-upgrade: A-20260326_org_max_query_limit_2000
-- Raise organization maxQueryLimit from legacy default 1000 to 2000.
-- Custom values (anything other than exactly '1000') are preserved.
UPDATE `config_organization_configuration`
SET `value` = '2000'
WHERE `key` = 'odc.sqlexecute.default.maxQueryLimit'
  AND `value` = '1000';

-- data-upgrade: A-20260326_rule_max_query_limit_2000
-- Raise sql-console max-query-limit applying rows that still hold the legacy
-- default 1000 (default/prod style). Rows with 100000 or other custom values stay.
UPDATE `regulation_rule_applying` rra
SET rra.properties_json = '{"${com.oceanbase.odc.builtin-resource.regulation.rule.sql-console.max-query-limit.metadata.name}":2000}'
WHERE rra.properties_json = '{"${com.oceanbase.odc.builtin-resource.regulation.rule.sql-console.max-query-limit.metadata.name}":1000}'
  AND rra.rule_metadata_id = (
    SELECT rrm.id
    FROM `regulation_rule_metadata` rrm
    WHERE rrm.type = 'SQL_CONSOLE'
      AND rrm.name = '${com.oceanbase.odc.builtin-resource.regulation.rule.sql-console.max-query-limit.name}'
  );

-- data-upgrade: A-20260326_rule_meta_max_query_limit_2000
-- Align persisted property-metadata default_values so new rulesets prefill 2000.
UPDATE `regulation_rule_metadata_property_metadata`
SET `default_values` = '["2000"]'
WHERE `name` = '${com.oceanbase.odc.builtin-resource.regulation.rule.sql-console.max-query-limit.metadata.name}'
  AND `default_values` = '["1000"]';
