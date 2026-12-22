package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.core.infra.declarative.orchestrators.crud.AutoCrud;
import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.annotations.ListToolbarButton;
import io.mateu.uidl.annotations.Style;
import io.mateu.uidl.annotations.ViewToolbarButton;
import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.domain.Form;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Service;

/**
 * The form definitions this engine holds.
 *
 * <p>A definition's detail has <em>Visual editor</em>, and the list <em>New in visual editor</em>: both open
 * {@link FormEditor}, the drag-and-drop editor with its live preview. A definition imported from git or a
 * directory is replaced by the next import of its file, so the editor says so above the canvas — an edit made
 * there is kept by committing the form it shows (its JSON) where the definitions live; one made to a form only
 * this engine has stays as it is.
 */
@Service
@Scope("prototype")
@RequiredArgsConstructor
@Style("width: 100%;")
public class Forms extends AutoCrud<Form> {

    final FormRepository formRepository;
    final org.springframework.beans.factory.ObjectProvider<FormEditor> formEditors;

    @Override
    public CrudStore<Form> store() {
        return new CrudStore<>() {
            @Override
            public java.util.Optional<Form> findById(String id) {
                return formRepository.findById(id);
            }

            @Override
            public String save(Form form) {
                // this page edits the definition: how the form looks comes with its file, and stays
                var layout = form.id() == null ? null : formRepository.findById(form.id()).map(Form::layout).orElse(null);
                return formRepository.save(new Form(form.id(), form.name(), form.description(), form.fields(),
                        form.requiredScopes(), form.requiredRoles(), layout));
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

    /** The definition on screen, in the visual editor. */
    @ViewToolbarButton
    @Label("Visual editor")
    public FormEditor visualEditor(HttpRequest httpRequest) {
        return formEditors.getObject().load(httpRequest.getComponentState(Form.class).id());
    }

    /**
     * A new form, opened in the visual editor. It starts with a heading so that it is a valid form from the
     * first save (a form has at least one entry); the id is fresh and can be changed in the editor.
     */
    @ListToolbarButton(rowsSelectedRequired = false)
    @Label("New in visual editor")
    public FormEditor newInVisualEditor() {
        var id = "form-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        formRepository.save(new Form(id, "New form", null,
                java.util.List.of(new io.mateu.workflow.domain.Field("title", null, null, null, false, null,
                        java.util.List.of(), null, false, "header", "New form", 2, null, null, null, null)),
                java.util.List.of(), java.util.List.of()));
        return formEditors.getObject().load(id);
    }
}
