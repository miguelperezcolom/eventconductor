-- MariaDB twin of db/migration/forms/V11__field_display_element.sql: a form entry can be a display
-- element (header, paragraph, markdown, quote, notice, divider, image or web component), stored as one
-- JSON object read and written only with the field. Existing rows keep NULL.

ALTER TABLE field_entity ADD COLUMN display_element LONGTEXT;
