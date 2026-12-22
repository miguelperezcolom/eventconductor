-- A field can now be an output: it shows the process variable of the same id, read-only, and is
-- never submitted (Field.output). Existing rows get FALSE — every field was an input until now.

ALTER TABLE field_entity ADD COLUMN output_only BOOLEAN NOT NULL DEFAULT FALSE;
