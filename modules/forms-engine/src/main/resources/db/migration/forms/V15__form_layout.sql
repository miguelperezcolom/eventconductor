-- How a form looks, read from the .ui.yaml next to its file, as JSON. Existing rows keep NULL: their entries
-- follow each other, as until now.

ALTER TABLE form_entity ADD COLUMN layout TEXT;
