package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.core.infra.declarative.orchestrators.crud.AutoCrud;
import io.mateu.uidl.annotations.Style;
import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.domain.Form;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Service;

/**
 * The form definitions this engine imported.
 *
 * <p>The detail carries no "Graph editor" button any more. {@link FormEditor} is still there and
 * still works — nothing about it was removed — but a definition is imported from git, so editing
 * one on screen produces a form that the next import silently replaces. Offering the button on the
 * screen that shows an imported definition invites exactly that, and the loss is quiet: the edit
 * simply is not there the next time anyone looks.
 */
@Service
@Scope("prototype")
@RequiredArgsConstructor
@Style("width: 100%;")
public class Forms extends AutoCrud<Form> {

    final FormRepository formRepository;

    @Override
    public CrudStore<Form> store() {
        return new CrudStore<>() {
            @Override
            public java.util.Optional<Form> findById(String id) {
                return formRepository.findById(id);
            }

            @Override
            public String save(Form form) {
                return formRepository.save(keepComponentAttributes(form, formRepository.findById(form.id()).orElse(null)));
            }

            @Override
            public java.util.List<Form> findAll() {
                return formRepository.findAll();
            }

            @Override
            public void deleteAllById(java.util.List<String> ids) {
                formRepository.deleteAllById(ids);
            }
        };
    }

    /**
     * A web component's attributes as they were stored, for every component this save carries none for.
     *
     * <p>This generic editor cannot edit a map nested in a row, and the framework rebuilds the saved form
     * without it: saving a form from here, even unchanged, emptied every component's attributes. They are
     * edited in the definition (or the form editor), so a save from here keeps them — matched by entry id,
     * which is unique within a form.
     */
    static Form keepComponentAttributes(Form saved, Form stored) {
        if (saved == null || stored == null || saved.fields() == null || stored.fields() == null) {
            return saved;
        }
        var before = new java.util.HashMap<String, java.util.Map<String, String>>();
        stored.fields().stream()
                .filter(f -> f.id() != null && f.attributes() != null && !f.attributes().isEmpty())
                .forEach(f -> before.put(f.id(), f.attributes()));
        if (before.isEmpty()) {
            return saved;
        }
        var fields = saved.fields().stream().map(f -> f.display() && (f.attributes() == null || f.attributes().isEmpty())
                        && before.containsKey(f.id())
                ? new io.mateu.workflow.domain.Field(f.id(), f.label(), f.dataType(), f.stereotype(), f.required(),
                        f.description(), f.options(), f.optionsSource(), f.output(), f.element(), f.text(), f.level(),
                        f.theme(), f.tag(), before.get(f.id()), f.src())
                : f).toList();
        return new Form(saved.id(), saved.name(), saved.description(), fields, saved.requiredScopes(), saved.requiredRoles());
    }
}
