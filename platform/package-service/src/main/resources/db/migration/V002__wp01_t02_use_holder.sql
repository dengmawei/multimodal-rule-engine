-- Apply once only when metadata shows holder_id absent. Never changes unrelated tables.
-- NULL is reserved for pre-release test records with no trustworthy holder attribution.
ALTER TABLE package_material_reference ADD COLUMN holder_id VARCHAR(128), ADD COLUMN purpose VARCHAR(64);
