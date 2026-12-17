-- See db/migration/forms/V13: a field's label, widened.

ALTER TABLE field_entity MODIFY COLUMN label LONGTEXT NULL;
