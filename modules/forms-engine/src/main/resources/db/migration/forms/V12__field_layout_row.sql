-- Entries of a form can now share a row (Field.row): consecutive entries with the same row are shown side
-- by side. Existing rows keep NULL — every entry took a line of its own until now. A web component that
-- answers (Field.answer) needs no column: it is stored with the rest of the element in display_element.

ALTER TABLE field_entity ADD COLUMN layout_row VARCHAR(255);
