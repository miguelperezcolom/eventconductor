-- A form entry can now be a display element instead of an input field: a header, paragraph, markdown,
-- quote, notice, divider, image or web component (Field.element and its properties). Stored as one JSON
-- object, like options: read and written only with the field, never queried. Existing rows keep NULL —
-- every entry was an input field until now.

ALTER TABLE field_entity ADD COLUMN display_element TEXT;
