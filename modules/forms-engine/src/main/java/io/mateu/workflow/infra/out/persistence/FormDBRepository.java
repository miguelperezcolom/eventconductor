package io.mateu.workflow.infra.out.persistence;

import io.mateu.uidl.data.FieldDataType;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.services.FormValidator;
import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.FieldOption;
import io.mateu.workflow.domain.FieldOptionsSource;
import io.mateu.workflow.domain.Form;
import io.mateu.core.infra.JsonSerializer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Service
@Slf4j
@ConditionalOnProperty(name = "forms.persistence", havingValue = "jpa")
@RequiredArgsConstructor
public class FormDBRepository implements FormRepository {

    /**
     * What {@code form-schema.json} documents as the default when a definition omits
     * {@code stereotype}. Jackson leaves the record component null, and every write path — the Crud
     * UI, git import, MCP — can produce one.
     */
    private static final FieldStereotype DEFAULT_STEREOTYPE = FieldStereotype.regular;

    final FormEntityRepository formEntityRepository;
    final FieldEntityRepository fieldEntityRepository;
    final FormValidator formValidator;

    @Override
    public Optional<Form> findById(String id) {
        return formEntityRepository.findById(id)
                .map(this::map);
    }

    private Form map(FormEntity formEntity) {
        return new Form(
                formEntity.getId(),
                formEntity.getName(),
                formEntity.getDescription(),
                fieldEntityRepository.findByFormIdOrderByFieldOrderAsc(formEntity.getId()).stream()
                        .map(this::field).toList(),
                readStrings(formEntity.getRequiredScopes()),
                readStrings(formEntity.getRequiredRoles()),
                formEntity.getLayout());
    }

    private Field field(FieldEntity fieldEntity) {
        var display = readDisplay(fieldEntity.getDisplayElement());
        return new Field(
                fieldEntity.getId(),
                fieldEntity.getLabel(),
                fieldEntity.getDataType() == null ? null : FieldDataType.valueOf(fieldEntity.getDataType()),
                display != null ? null
                        : fieldEntity.getStereotype() == null
                        ? DEFAULT_STEREOTYPE
                        : FieldStereotype.valueOf(fieldEntity.getStereotype()),
                fieldEntity.isRequired(),
                fieldEntity.getDescription(),
                readOptions(fieldEntity.getOptions()),
                readOptionsSource(fieldEntity.getOptionsSource()),
                fieldEntity.isOutput(),
                display == null ? null : display.element(),
                display == null ? null : display.text(),
                display == null ? null : display.level(),
                display == null ? null : display.theme(),
                display == null ? null : display.tag(),
                display == null ? null : display.attributes(),
                display == null ? null : display.src(),
                fieldEntity.getLayoutRow(),
                display != null && Boolean.TRUE.equals(display.answer()));
    }

    /** What a display element stores in {@code display_element}. */
    record StoredDisplay(String element, String text, Integer level, String theme, String tag,
                         java.util.Map<String, String> attributes, String src, Boolean answer) {
    }

    private StoredDisplay readDisplay(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JsonSerializer.pojoFromJson(json, StoredDisplay.class);
        } catch (Exception e) {
            // Shown as a paragraph saying so rather than dropped: an entry silently missing from a form
            // reads as "nothing to see here", and it may have been the warning the person needed.
            log.error("A form's display element could not be read from '{}'", json, e);
            return new StoredDisplay("notice", "This part of the form could not be read.", null, "error",
                    null, null, null, null);
        }
    }

    private String writeDisplay(Field field) {
        return !field.display() ? null : JsonSerializer.toJson(new StoredDisplay(field.element(), field.text(),
                field.level(), field.theme(), field.tag(),
                field.attributes() == null || field.attributes().isEmpty() ? null : field.attributes(), field.src(),
                field.answer() ? Boolean.TRUE : null));
    }

    /**
     * The form's requirements back. Before they were stored a JPA deployment dropped them on save, so
     * a form declaring {@code requiredRoles} was anyone's: authorization saw no requirement, and the
     * human-task announcements carried none.
     */
    private List<String> readStrings(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return JsonSerializer.listFromJson(json, String.class);
        } catch (Exception e) {
            // Fail closed: a requirement that cannot be read is one nobody meets. Reading it as "none"
            // would open a restricted form's tasks to everyone because a column got corrupted.
            log.error("A form's requirements could not be read from '{}' — its tasks are refused to everyone until"
                    + " the form is imported again", json, e);
            return List.of(UNREADABLE_REQUIREMENT);
        }
    }

    /** What an unreadable requirement reads as: a scope or role no caller holds. */
    static final String UNREADABLE_REQUIREMENT = "eventconductor:unreadable-requirement";

    private String writeStrings(List<String> values) {
        return values == null || values.isEmpty() ? null : JsonSerializer.toJson(values);
    }

    /** The stored JSON array back as options; absent, empty or unreadable reads as no options. */
    private List<FieldOption> readOptions(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return JsonSerializer.listFromJson(json, FieldOption.class);
        } catch (Exception e) {
            log.error("Field options could not be read from '{}' — the field will offer none", json, e);
            return List.of();
        }
    }

    /** The stored descriptor back; absent or unreadable reads as no source. */
    private FieldOptionsSource readOptionsSource(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JsonSerializer.pojoFromJson(json, FieldOptionsSource.class);
        } catch (Exception e) {
            log.error("A field's options source could not be read from '{}' — the field will have none", json, e);
            return null;
        }
    }

    /** Options as the JSON array to store, or null when the field offers none — no "[]" rows. */
    private String writeOptions(List<FieldOption> options) {
        return options == null || options.isEmpty() ? null : JsonSerializer.toJson(options);
    }

    /**
     * Replaces the form's fields rather than merging them: a save carries the whole form, so a field
     * dropped from the definition has to disappear from the table too. Upserting alone left it
     * behind, and the next read handed the caller back a field the form no longer declares.
     */
    @Override
    @Transactional
    public String save(Form form) {
        formValidator.validate(form);
        fieldEntityRepository.deleteByFormId(form.id());
        var fields = form.fields() == null ? List.<Field>of() : form.fields();
        for (int order = 0; order < fields.size(); order++) {
            var field = fields.get(order);
            fieldEntityRepository.save(new FieldEntity(
                    form.id(),
                    field.id(),
                    field.label(),
                    field.dataType() == null ? null : field.dataType().name(),
                    field.display() ? null : (field.stereotype() == null ? DEFAULT_STEREOTYPE : field.stereotype()).name(),
                    field.required(),
                    field.description(),
                    writeOptions(field.options()),
                    field.optionsSource() == null ? null : JsonSerializer.toJson(field.optionsSource()),
                    order,
                    field.output(),
                    writeDisplay(field),
                    field.row() == null || field.row().isBlank() ? null : field.row()
            ));
        }
        formEntityRepository.save(new FormEntity(
                form.id(), form.name(), form.description(),
                writeStrings(form.requiredScopes()), writeStrings(form.requiredRoles()),
                form.layout()
        ));
        return form.id();
    }

    @Override
    public List<Form> findAll() {
        return formEntityRepository.findAll().stream().map(this::map).toList();
    }

    @Override
    @Transactional
    public void deleteAllById(List<String> selectedIds) {
        if (selectedIds.isEmpty()) {
            return;
        }
        // Fields first: nothing cascades here, and orphaned rows would be picked up again by a later
        // form that reuses the id — git import re-creates a form under a fresh UUID on every run.
        fieldEntityRepository.deleteByFormIdIn(selectedIds);
        formEntityRepository.deleteAllById(selectedIds);
    }
}
