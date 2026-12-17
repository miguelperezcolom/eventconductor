-- A field's label is the question a person reads, as long as the form's author wrote it. It was
-- VARCHAR(255), from a mapping with no length, so a long question could not be stored. TEXT, like the
-- field's description (V6). Metadata-only in PostgreSQL.

ALTER TABLE field_entity ALTER COLUMN label TYPE TEXT;
