package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.uidl.annotations.ListToolbarButton;
import io.mateu.uidl.annotations.ViewToolbarButton;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.domain.Form;
import io.mateu.workflow.application.services.FormValidator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Form definitions → the visual editor: from a definition's detail, and a new form from the list. */
class FormsVisualEditorEntryTest {

    @Test
    void bothEntriesAreToolbarButtonsAndNewNeedsNoSelectedRow() throws Exception {
        assertThat(Forms.class.getMethod("visualEditor", io.mateu.uidl.interfaces.HttpRequest.class)
                .isAnnotationPresent(ViewToolbarButton.class)).isTrue();
        var onList = Forms.class.getMethod("newInVisualEditor").getAnnotation(ListToolbarButton.class);
        assertThat(onList).isNotNull();
        // Left at its default (true) the button stays greyed out until a row is ticked.
        assertThat(onList.rowsSelectedRequired()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void newInVisualEditorSavesAValidFormAndOpensIt() throws Exception {
        var repository = mock(FormRepository.class);
        var saved = ArgumentCaptor.forClass(Form.class);
        when(repository.save(saved.capture())).thenAnswer(i -> ((Form) i.getArgument(0)).id());
        when(repository.findById(any())).thenAnswer(i -> Optional.of(saved.getValue()));
        ObjectProvider<FormEditor> editors = mock(ObjectProvider.class);
        when(editors.getObject()).thenReturn(new FormEditor(repository));

        var editor = new Forms(repository, editors).newInVisualEditor();

        var form = saved.getValue();
        assertThat(form.id()).startsWith("form-");
        // The schema and the invariants: throws if the new form were not a valid one.
        var init = FormValidator.class.getDeclaredMethod("init");
        init.setAccessible(true);
        var validator = new FormValidator();
        init.invoke(validator);
        validator.validate(form);
        assertThat(editor.editor.attributes().get("value")).contains(form.id());
        verify(repository).save(any());
    }
}
