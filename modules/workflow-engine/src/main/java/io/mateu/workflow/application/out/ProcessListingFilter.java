package io.mateu.workflow.application.out;

import io.mateu.workflow.domain.aggregates.ProcessStatus;

import java.time.LocalDateTime;
import java.util.Set;

/**
 * Everything the process listing filters by, in one value.
 *
 * <p>A record rather than a fifth, sixth and seventh parameter on {@code searchSummaries}. Every
 * store has to apply all of it — one that quietly ignored a field would serve a page that does not
 * answer the question that was asked, and the operator has no way to tell — and a record is what
 * makes "all of it" something the compiler notices when the set grows again.
 *
 * <p>Every field is optional; null means "do not narrow by this". {@code onlyErrors} is the
 * exception, a boolean because it predates the rest and is a toggle rather than a value. It is
 * redundant with {@code status = ERROR} and both are honoured, ANDed like everything else.
 *
 * <p>{@code businessKey} narrows by that field alone, unlike {@code searchText} which matches it or
 * the name. It is the business identifier an operator has in hand — an order number, a booking
 * reference — and filtering a listing down to it is the query they reach for most.
 *
 * @param searchText           matched against name and business key, case-insensitively
 * @param onlyErrors           the pre-existing toggle
 * @param workflowDefinitionId exact match
 * @param status               any-of match; null or empty = don't narrow
 * @param createdFrom          inclusive lower bound on creation
 * @param createdTo            inclusive upper bound on creation
 * @param businessKey          matched against business key alone, case-insensitively, as a substring
 */
public record ProcessListingFilter(
        String searchText,
        boolean onlyErrors,
        String workflowDefinitionId,
        Set<ProcessStatus> status,
        LocalDateTime createdFrom,
        LocalDateTime createdTo,
        String businessKey,
        /**
         * Only processes of these definitions — how a tag filter reaches the store: the console
         * resolves the tag to the definitions that carry it. Null or empty narrows nothing; a non-empty
         * set that matches no definition yields an empty listing (the caller passes a sentinel).
         */
        Set<String> workflowDefinitionIds,
        /**
         * Conditions on the processes' search attributes, all of which must hold (2.30; see
         * {@link io.mateu.workflow.search.SearchAttributeFilter}). Null or empty narrows nothing.
         */
        java.util.List<io.mateu.workflow.search.SearchAttributeFilter> searchAttributes,
        /**
         * Only processes no other process started — leaves out the child runs of PROCESS steps (a forEach
         * over PROCESS starts one per item, business key {@code parent:<step execution>}), which the
         * console lists under their parent rather than beside it. False lists every process.
         */
        boolean topLevelOnly,
        /**
         * Only processes started by this subject (their initiator's, the {@code initiatingActor} column): an exact
         * match. Sub-processes count as started by whoever started their parent. Null or blank narrows nothing.
         */
        String startedBy) {

    /** The shape before the started-by filter: anyone's. */
    public ProcessListingFilter(String searchText, boolean onlyErrors, String workflowDefinitionId,
                                Set<ProcessStatus> status, LocalDateTime createdFrom, LocalDateTime createdTo,
                                String businessKey, Set<String> workflowDefinitionIds,
                                java.util.List<io.mateu.workflow.search.SearchAttributeFilter> searchAttributes,
                                boolean topLevelOnly) {
        this(searchText, onlyErrors, workflowDefinitionId, status, createdFrom, createdTo, businessKey,
                workflowDefinitionIds, searchAttributes, topLevelOnly, null);
    }

    /** A copy that lists only the processes {@code subject} started (null: anyone's). */
    public ProcessListingFilter withStartedBy(String subject) {
        return new ProcessListingFilter(searchText, onlyErrors, workflowDefinitionId, status, createdFrom, createdTo,
                businessKey, workflowDefinitionIds, searchAttributes, topLevelOnly, subject);
    }

    /** Null and blank both mean "anyone's"; normalised here so no store has to decide. */
    public String normalisedStartedBy() {
        return startedBy == null || startedBy.isBlank() ? null : startedBy.strip();
    }

    /** The listing with nothing but a text box and the errors toggle — what every caller had. */
    public static ProcessListingFilter of(String searchText, boolean onlyErrors) {
        return new ProcessListingFilter(searchText, onlyErrors, null, null, null, null, null, null, null, false);
    }

    /** The shape before the top-level toggle: every process, children included. */
    public ProcessListingFilter(String searchText, boolean onlyErrors, String workflowDefinitionId,
                                Set<ProcessStatus> status, LocalDateTime createdFrom, LocalDateTime createdTo,
                                String businessKey, Set<String> workflowDefinitionIds,
                                java.util.List<io.mateu.workflow.search.SearchAttributeFilter> searchAttributes) {
        this(searchText, onlyErrors, workflowDefinitionId, status, createdFrom, createdTo, businessKey,
                workflowDefinitionIds, searchAttributes, false);
    }

    /** A copy that lists only top-level processes ({@code true}) or every process ({@code false}). */
    public ProcessListingFilter withTopLevelOnly(boolean topLevelOnly) {
        return new ProcessListingFilter(searchText, onlyErrors, workflowDefinitionId, status, createdFrom, createdTo,
                businessKey, workflowDefinitionIds, searchAttributes, topLevelOnly, startedBy);
    }

    /** The shape before search attributes; null narrows nothing. */
    public ProcessListingFilter(String searchText, boolean onlyErrors, String workflowDefinitionId,
                                Set<ProcessStatus> status, LocalDateTime createdFrom, LocalDateTime createdTo,
                                String businessKey, Set<String> workflowDefinitionIds) {
        this(searchText, onlyErrors, workflowDefinitionId, status, createdFrom, createdTo, businessKey,
                workflowDefinitionIds, null);
    }

    /** A copy narrowed by these search-attribute conditions as well (replacing any it had). */
    public ProcessListingFilter withSearchAttributes(java.util.List<io.mateu.workflow.search.SearchAttributeFilter> conditions) {
        return new ProcessListingFilter(searchText, onlyErrors, workflowDefinitionId, status, createdFrom, createdTo,
                businessKey, workflowDefinitionIds, conditions, topLevelOnly, startedBy);
    }

    /** The shape every caller had before a definition-set (tag) filter existed; null narrows nothing. */
    public ProcessListingFilter(String searchText, boolean onlyErrors, String workflowDefinitionId,
                                Set<ProcessStatus> status, LocalDateTime createdFrom, LocalDateTime createdTo,
                                String businessKey) {
        this(searchText, onlyErrors, workflowDefinitionId, status, createdFrom, createdTo, businessKey, null, null);
    }

    /**
     * The shape every caller had before a business-key filter existed. Kept so those callers — and
     * the tests that pin the other filters — read unchanged; a null business key narrows nothing.
     */
    public ProcessListingFilter(String searchText, boolean onlyErrors, String workflowDefinitionId,
                                Set<ProcessStatus> status, LocalDateTime createdFrom, LocalDateTime createdTo) {
        this(searchText, onlyErrors, workflowDefinitionId, status, createdFrom, createdTo, null, null, null);
    }

    /**
     * Whether anything beyond text and the errors toggle is set.
     *
     * <p>Asked by the read-model path, which can apply those two and none of the others. It answers
     * by declining the listing rather than by serving one that ignores half the filter — see
     * {@code SimpleProcessCrudAdapter}. The business key is on this side of the line with the other
     * value filters: the index could match it, but the listing keeps one rule — text and errors on
     * the index, everything else on the write side — rather than a per-field patchwork.
     */
    public boolean hasNarrowingBeyondText() {
        return hasNarrowingBeyondTextAndAttributes() || normalisedSearchAttributes() != null;
    }

    /**
     * Whether anything beyond text, the errors toggle and search attributes is set — the three the
     * process index can answer (since 2.30 it holds the attributes too). The top-level toggle is not one
     * of them: an index store answers it or declines the listing (see {@code ProcessIndexRepository}).
     */
    public boolean hasNarrowingBeyondTextAndAttributes() {
        return workflowDefinitionId != null || (status != null && !status.isEmpty())
                || createdFrom != null || createdTo != null || normalisedBusinessKey() != null
                || normalisedDefinitionIds() != null || normalisedStartedBy() != null;
    }

    /** Null and empty both mean "no attribute filter"; normalised here so no store has to decide. */
    public java.util.List<io.mateu.workflow.search.SearchAttributeFilter> normalisedSearchAttributes() {
        return searchAttributes == null || searchAttributes.isEmpty() ? null : searchAttributes;
    }

    /** Null and blank both mean "no text filter"; normalised here so no store has to decide. */
    public String normalisedSearchText() {
        return searchText == null || searchText.isBlank() ? null : searchText;
    }

    /** Null and blank both mean "no business-key filter"; normalised here so no store has to decide. */
    public String normalisedBusinessKey() {
        return businessKey == null || businessKey.isBlank() ? null : businessKey;
    }

    /** Null and empty both mean "no definition-set filter"; normalised here so no store has to decide. */
    public Set<String> normalisedDefinitionIds() {
        return workflowDefinitionIds == null || workflowDefinitionIds.isEmpty() ? null : workflowDefinitionIds;
    }

    /** Null and empty both mean "no status filter"; normalised here so no store has to decide. */
    public Set<ProcessStatus> normalisedStatuses() {
        return status == null || status.isEmpty() ? null : status;
    }
}
