-- MariaDB twin of db/migration/forms/V12__field_layout_row.sql: entries with the same row are shown side by
-- side. Existing rows keep NULL (a line of their own).

ALTER TABLE field_entity ADD COLUMN layout_row VARCHAR(255);
