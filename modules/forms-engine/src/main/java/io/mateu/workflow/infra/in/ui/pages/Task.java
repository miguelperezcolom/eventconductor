package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.workflow.infra.in.ui.security.SignedInUser;
import io.mateu.uidl.StyleConstants;
import io.mateu.uidl.annotations.Action;
import io.mateu.uidl.data.*;
import io.mateu.uidl.fluent.Component;
import io.mateu.uidl.fluent.Form;
import io.mateu.uidl.interfaces.*;
import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.services.TaskFormValues;
import io.mateu.workflow.application.usecases.completetask.CompleteTaskCommand;
import io.mateu.workflow.application.usecases.completetask.CompleteTaskUseCase;
import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.FormExecutionStatus;
import io.mateu.workflow.domain.Value;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.infra.in.ui.FormsRoutes;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * One task: claim it, fill its form in, complete it. Reached at {@link FormsRoutes#TASK} — the
 * route is registered in {@link FormsRoutes}, not declared here: an {@code @UI} on this class would
 * mount it as an app of its own at the literal path, which is what left the route "Not found."
 * inside {@code /_forms}.
 *
 * <p>A prototype, because the task it is on is a field: a singleton would hand one person's task id
 * to whoever's request came next.
 */
@Slf4j
@Service
@Scope("prototype")
@RequiredArgsConstructor
@Action(id = "complete", validationRequired = true)
@Action(id = "claim")
@Action(id = "release")
@Action(id = "back")
public class Task implements ComponentTreeSupplier, ValidationSupplier, ActionHandler, StateSupplier,
        RestSourceSupplier, Hydratable {

    final FormExecutionRepository formExecutionRepository;
    final FormRepository formRepository;
    final StreamOperations streamBridge;
    final CompleteTaskUseCase completeTaskUseCase;
    final io.mateu.workflow.application.services.TaskAuthorization taskAuthorization;
    final io.mateu.workflow.application.services.TaskCallers taskCallers;
    final io.mateu.workflow.application.usecases.claimtask.ClaimTaskUseCase claimTaskUseCase;
    final io.mateu.workflow.application.usecases.releasetask.ReleaseTaskUseCase releaseTaskUseCase;
    /** The operator's web components (forms.web-components); absent in a context that does not bind them. */
    final org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.infra.config.FormsWebComponentsProperties> webComponents;

    String _taskId;

    /**
     * The task this page is on, read off the route it was asked for.
     *
     * <p>Mateu fills {@code _taskId} from the route by position, and before 3.0-alpha.385 it lined a
     * registry route ({@code forms/task/:_taskId}, stored without its leading slash) up against the
     * request's ({@code /forms/task/<id>}) one segment out: every task page was asked for the task
     * called "task". Reading the id here makes the page right on either side of that fix.
     */
    @Override
    public void hydrate(HttpRequest httpRequest) {
        var request = httpRequest == null ? null : httpRequest.runActionRq();
        var fromRoute = taskIdOf(request == null ? null : request.route());
        if (fromRoute != null) {
            _taskId = fromRoute;
        }
    }

    /** The task id in a route to this page, or null when the route is not one. */
    static String taskIdOf(String route) {
        if (route == null) {
            return null;
        }
        var path = route.contains("?") ? route.substring(0, route.indexOf('?')) : route;
        var prefix = FormsRoutes.TASK.substring(0, FormsRoutes.TASK.indexOf(":"));
        if (!path.startsWith(prefix)) {
            return null;
        }
        var id = path.substring(prefix.length());
        return id.isBlank() || id.contains("/") ? null : id;
    }

    /**
     * The field's choices as the UI's own options. A field that declares none gets an empty list,
     * which is what a free-input field has always sent.
     */
    private List<Option> options(io.mateu.workflow.domain.Field field) {
        return field.options().stream()
                .map(option -> new Option(option.value(), option.label()))
                .toList();
    }

    /**
     * The field's REST source as the UI's own descriptor, or null when the field has none. The
     * engine hands it over and stops there: the fetch is the renderer's, from the browser or —
     * when the descriptor says {@code proxy} — through the server.
     */
    static RestDataSource optionsSource(io.mateu.workflow.domain.Field field) {
        var source = field.optionsSource();
        // Built by name rather than by position: mateu grew a `ref` component in 3.0-alpha.294,
        // and a positional constructor turns every such addition into a compile error at best and
        // a silently shifted argument at worst.
        return source == null ? null : RestDataSource.builder()
                .url(source.url())
                .method(source.method())
                .headers(source.headers())
                .body(source.body())
                .itemsPath(source.itemsPath())
                .valuePath(source.valuePath())
                .labelPath(source.labelPath())
                .proxy(source.proxy())
                .build();
    }

    /**
     * What this task's fields fetch their choices from, so that a proxy fetch has something to
     * resolve against: mateu reads a proxied source from what the view declared, and a form built
     * at runtime from a stored definition has no annotation for it to read.
     *
     * <p>Read from the repository on every call, which is the whole condition of the proxy not
     * being an open relay: the endpoint comes from the stored definition, never from the request or
     * the component state. The only thing taken from the request is which task this page is on, and
     * that only chooses among definitions the server already holds.
     */
    @Override
    public List<DeclaredRestSource> declaredRestSources() {
        if (_taskId == null || _taskId.isBlank()) {
            return List.of();
        }
        return formExecutionRepository.findById(_taskId)
                .flatMap(execution -> formRepository.findById(execution.formId()))
                .map(form -> form.fields().stream()
                        .filter(field -> field.optionsSource() != null)
                        .map(field -> new DeclaredRestSource(
                                RestSourceKind.OPTIONS, field.id(), optionsSource(field)))
                        .toList())
                .orElse(List.of());
    }

    /**
     * The task this page is on, if the person asking may see it: by what it names
     * ({@code TaskVisibility}) and by what its form requires ({@code TaskAuthorization}) — the rule of
     * the lists and of the REST API ({@code TaskInbox#get}), here because a task's link travels. Every
     * method that sends anything of the task to the browser reads it through here; a task that does
     * not exist and one that is not theirs to see are the same answer.
     */
    private java.util.Optional<io.mateu.workflow.domain.FormExecution> visibleTask(HttpRequest httpRequest) {
        if (_taskId == null || _taskId.isBlank()) {
            return java.util.Optional.empty();
        }
        var caller = taskCallers.forUser(SignedInUser.name(httpRequest).orElse(null));
        return formExecutionRepository.findById(_taskId)
                .filter(task -> caller != null
                        && io.mateu.workflow.application.services.TaskVisibility.canSee(task, caller)
                        && (!taskAuthorization.enabled()
                        || taskAuthorization.permittedFormIds().contains(task.formId())));
    }

    /** The page of a task there is nothing to show of: a line saying why, and the way back. */
    private Component notice(String message) {
        return Form.builder()
                .title("Task " + _taskId)
                .style(StyleConstants.CONTAINER)
                .subtitle(message)
                .content(List.of())
                .button(Button.builder().label("Back to list").actionId("back").build())
                .build();
    }

    @Override
    public Component component(HttpRequest httpRequest) {

        var visible = visibleTask(httpRequest);
        if (visible.isEmpty()) {
            return notice("This task is not offered to you.");
        }
        var execution = visible.get();
        var found = formRepository.findById(execution.formId());
        if (found.isEmpty()) {
            // Never imported, or removed while the task was open: said, rather than a server error.
            return notice("The form of this task ('" + execution.formId() + "') is not in the catalogue,"
                    + " so it cannot be filled in. Ask whoever manages the forms to import it.");
        }
        var form = found.get();
        var username = SignedInUser.name(httpRequest).orElse(null);
        var open = isOpen(execution);
        var unassigned = execution.userId() == null || execution.userId().isBlank();
        // Editable by whoever claimed it while it is open — the rule Complete enforces, so a field is
        // never offered to someone whose answer would be refused.
        var mine = open && username != null && username.equals(execution.userId());

        var variables = io.mateu.workflow.infra.in.ui.FormDisplay.variables(execution);
        var registry = webComponentRegistry(webComponents);
        // Entries sharing a row side by side; each one a display element (a header, a notice, a web
        // component — shown, never an input, unless it answers) or an input field.
        List<Component> rows = io.mateu.workflow.infra.in.ui.FormDisplay.layout(form.fields(), field ->
                io.mateu.workflow.infra.in.ui.FormDisplay.component(field, variables, registry, mine)
                        .orElseGet(() -> FormField.builder()
                                .id(field.id())
                                .label(field.label())
                                .dataType(field.dataType())
                                .stereotype(field.stereotype())
                                .required(field.required() && !field.output())
                                // An output shows a process variable: never editable, whoever holds the task.
                                .readOnly(!mine || field.output())
                                .description(field.description())
                                .options(options(field))
                                .optionsSource(optionsSource(field))
                                .build()));

        var page = Form.builder()
                .title(form.name() == null || form.name().isBlank() ? "Task " + _taskId : form.name())
                .style(StyleConstants.CONTAINER)
                .subtitle(subtitle(execution, open, unassigned, mine))
                .content(rows)
                .button(Button.builder()
                        .label("Back to list")
                        .actionId("back")
                        .build());
        // Only the buttons that do something for this person, now: a disabled Claim next to a task
        // already claimed read as "claim it again" (a renderer may not even draw it as disabled),
        // and there was no way to hand a claimed task back.
        if (open && unassigned) {
            page.button(Button.builder()
                    .label("Claim")
                    .actionId("claim")
                    .build());
        }
        if (mine) {
            page.button(Button.builder()
                    .label("Release")
                    .actionId("release")
                    .build());
        }
        return page.button(Button.builder()
                        .label("Complete")
                        .actionId("complete")
                        .disabled(!mine)
                        .build())
                .build();
    }

    /** The registry of web components a form may show, or none when it is not configured. */
    static Map<String, String> webComponentRegistry(
            org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.infra.config.FormsWebComponentsProperties> provider) {
        var properties = provider == null ? null : provider.getIfAvailable();
        return properties == null || properties.getWebComponents() == null ? Map.of() : properties.getWebComponents();
    }

    /** Where the task stands, in the words the person needs to know what to do next. */
    static String subtitle(io.mateu.workflow.domain.FormExecution execution, boolean open, boolean unassigned,
                           boolean mine) {
        var state = FormExecutionStatus.CANCELLED.equals(execution.status()) ? "Cancelled"
                : !open ? "Completed" + (execution.userId() == null ? "" : " by " + execution.userId())
                : unassigned ? "Unassigned — claim it to fill it in"
                : mine ? "Claimed by you"
                : "Claimed by " + execution.userId();
        return state
                + " · priority " + execution.priorityOrDefault()
                + (execution.dueDate() == null ? "" : " · due " + execution.dueDate().toString().replace('T', ' ') + " UTC"
                        + (execution.isOverdue(io.mateu.workflow.application.services.TaskInboxOrder.nowUtc()) ? " (overdue)" : ""))
                + (execution.escalations() > 0 ? " · escalated" : "")
                + (unassigned && open && !execution.candidateGroups().isEmpty()
                        ? " · offered to " + String.join(", ", execution.candidateGroups()) : "")
                + (execution.businessKey() == null ? "" : " · " + execution.businessKey())
                + (execution.processId() == null ? "" : " · process " + execution.processId());
    }

    @Override
    public List<Validation> validations() {
        // Which fields the form requires — its definition, nothing of the task. None for a task or a form
        // that is not there: the page says so instead.
        var form = _taskId == null ? null : formExecutionRepository.findById(_taskId)
                .flatMap(execution -> formRepository.findById(execution.formId())).orElse(null);
        List<Validation> validations = new ArrayList<>();
        if (form == null) {
            return validations;
        }
        form.fields().stream().filter(field -> field.required() && field.asks()).forEach(field -> {
            validations.add(Validation.builder()
                            .fieldId(field.id())
                    .condition("state['" + field.id() + "']")
                    .message(field.label() + " is required")
                    .build());
        });
        return validations;
    }

    @Override
    public Object handleAction(String actionId, HttpRequest httpRequest) {
        if (actionId != null && actionId.startsWith(io.mateu.workflow.infra.in.ui.FormDisplay.ANSWER_ACTION)) {
            return answer(actionId.substring(io.mateu.workflow.infra.in.ui.FormDisplay.ANSWER_ACTION.length()), httpRequest);
        }
        if ("complete".equals(actionId)) {
            var execution = visibleTask(httpRequest).orElse(null);
            if (execution == null) {
                return this;
            }
            var username = SignedInUser.name(httpRequest).orElse(null);
            // Done by whoever claimed it, and only by them — the button is disabled for anyone else,
            // and this is what makes that more than a hint. The same rule as Tasks v2.
            if (!isOpen(execution) || username == null || !username.equals(execution.userId())) {
                log.info("task {} not completable by {} (status {}, assigned to {})",
                        _taskId, username, execution.status(), execution.userId());
                return this;
            }
            Map<String, Object> state = httpRequest.getComponentState(Map.class);
            try {
                completeTaskUseCase.handle(new CompleteTaskCommand(_taskId,
                        state.keySet().stream()
                                .filter(key -> !"_taskId".equals(key))
                                .filter(key -> state.get(key) != null)
                                .map(key -> new Value(key, state.get(key).toString())).toList()));
            } catch (io.mateu.workflow.application.services.FormSubmission.IncompleteSubmissionException
                     | io.mateu.workflow.application.services.FormSubmission.InvalidSubmissionException
                     | io.mateu.workflow.application.services.FormSubmission.OversizedValueException
                     | io.mateu.workflow.application.services.TaskActionRefusedException e) {
                // What the form refused is the person's to fix, not a bug: said as it is, the task stays open.
                // So is a task whose form is missing from the catalogue.
                throw new io.mateu.uidl.UserFacingException("Not completed", e.getMessage(), e);
            }

            return toTasks(httpRequest);
        }
        if ("claim".equals(actionId)) {
            // The caller, not a name: this used to write "miguel" into every task it claimed, and
            // Complete — enabled for the task's assignee — was then nobody's to press.
            var username = SignedInUser.name(httpRequest).orElseThrow(
                    () -> new IllegalStateException("Claiming a task needs a signed-in user"));
            try {
                // Offered to this person, its form allowing them, and nobody holding it: claiming
                // does not take work away from a person (ClaimTaskUseCase).
                claimTaskUseCase.handle(_taskId, taskCallers.forUser(username));
            } catch (io.mateu.workflow.application.services.TaskActionRefusedException
                     | io.mateu.workflow.application.services.TaskNotFoundException e) {
                log.info("task {} could not be claimed by {}: {}", _taskId, username, e.getMessage());
            }
        }
        if ("release".equals(actionId)) {
            var username = SignedInUser.name(httpRequest).orElse(null);
            // Handed back by whoever holds it (or a task admin): releasing does not take work away
            // from somebody else, any more than claiming does.
            try {
                releaseTaskUseCase.handle(_taskId, taskCallers.forUser(username));
            } catch (io.mateu.workflow.application.services.TaskActionRefusedException
                     | io.mateu.workflow.application.services.TaskNotFoundException e) {
                log.info("task {} not releasable by {}: {}", _taskId, username, e.getMessage());
            }
        }
        if ("back".equals(actionId)) {
            return toTasks(httpRequest);
        }
        return this;
    }

    /**
     * A web component that answers reported a new value: it goes into the page's state under the entry's id,
     * as a typed field's value would, and is submitted with the rest on Complete — where it is checked like
     * any answer. Only for whoever holds the open task, and only for an entry that answers: anything else is
     * left as it was.
     */
    Object answer(String fieldId, HttpRequest httpRequest) {
        var execution = visibleTask(httpRequest).orElse(null);
        var form = execution == null ? null : formRepository.findById(execution.formId()).orElse(null);
        var username = SignedInUser.name(httpRequest).orElse(null);
        var field = form == null ? java.util.Optional.<Field>empty()
                : form.fields().stream().filter(f -> fieldId.equals(f.id()) && f.answers()).findFirst();
        Map<String, Object> state = new HashMap<>();
        var current = httpRequest.runActionRq() == null ? null : httpRequest.runActionRq().componentState();
        if (current != null) {
            state.putAll(current);
        }
        if (field.isEmpty() || !isOpen(execution) || username == null || !username.equals(execution.userId())) {
            log.info("task {}: answer for '{}' from {} ignored", _taskId, fieldId, username);
            return new State(state);
        }
        var parameters = httpRequest.runActionRq().parameters();
        var value = io.mateu.workflow.infra.in.ui.FormDisplay.answered(parameters == null ? null : parameters.get("event"));
        if (value == null) {
            state.remove(fieldId);
        } else {
            state.put(fieldId, value);
        }
        return new State(state);
    }

    private static boolean isOpen(io.mateu.workflow.domain.FormExecution execution) {
        return FormExecutionStatus.PENDING.equals(execution.status())
                || FormExecutionStatus.ASSIGNED.equals(execution.status());
    }

    /**
     * To the tasks list, through the front door this page was reached by. Completing used to send
     * the browser to {@code /_forms} whatever console it was in; the list's route answers through
     * either door ({@link FormsRoutes}), so the base URL of this request is the right one.
     */
    private UICommand toTasks(HttpRequest httpRequest) {
        return UICommand.builder()
                .type(UICommandType.DispatchEvent)
                .data(new DispatchEventData(
                        "navigation-requested",
                        NavigationRequestedPayload.builder()
                                .route(FormsRoutes.TASKS)
                                .consumedRoute("")
                                .baseUrl(httpRequest.getBaseUrl())
                                .uriPrefix("")
                                .serverSideType("io.mateu.workflow.infra.in.ui.FormsHome")
                                .build()
                ))
                .build();
    }

    @Override
    public Object state(HttpRequest httpRequest) {
        Map<String, Object> state = new HashMap<>();
        // The task's values are the task: sent only to whoever may see it (the rule the page itself
        // applies), and only for a form that is there to say which of them it shows.
        visibleTask(httpRequest).ifPresent(execution -> formRepository.findById(execution.formId())
                // Saved answers, else the process variable of the same id (outputs show it, inputs start from it).
                .ifPresent(form -> state.putAll(TaskFormValues.initial(form, execution))));
        state.put("_taskId", _taskId);
        return state;
    }
}
