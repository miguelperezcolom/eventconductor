-- See db/migration/forms/V11: a form entry can be a display element, stored as one JSON object.
-- IF NOT EXISTS: a schema ddl-auto built may have the column already.

ALTER TABLE field_entity ADD COLUMN IF NOT EXISTS display_element LONGTEXT;
