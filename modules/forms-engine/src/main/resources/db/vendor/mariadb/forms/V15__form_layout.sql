-- MariaDB twin of db/migration/forms/V15__form_layout.sql: how a form looks, as JSON. Existing rows keep NULL.

ALTER TABLE form_entity ADD COLUMN layout LONGTEXT;
