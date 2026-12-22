package io.mateu.workflow.infra.in.ui;

import io.mateu.uidl.annotations.*;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.workflow.infra.in.ui.pages.FormExecutions;
import io.mateu.workflow.infra.in.ui.pages.Forms;

@UI("/_forms")
@FavIcon("/images/brand.svg")
@PageTitle("Forms")
@Logo("/images/brand.svg")
@Title("Forms")
public class FormsHome {

    // Operations only: executions and the two task lists. Designing forms moved to FormsAdminHome,
    // on a base URL of its own, so a deployment with two consoles can put it behind an
    // administrator's gate. The field keeps its name, so /forms/tasks is still /forms/tasks.
    //
    // FormsMenu is untouched and still offers all four — see its javadoc.
    @Menu
    FormsOperationsMenu forms;

    @Stereotype(FieldStereotype.html)
    String message = "<p>Welcome to the forms engine.</p>" +
            "<p>Here you will be able to create form definitions and form executions.</p>";

}
