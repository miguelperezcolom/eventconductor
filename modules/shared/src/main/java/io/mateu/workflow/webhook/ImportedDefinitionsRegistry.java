package io.mateu.workflow.webhook;

import java.util.Set;

/**
 * Remembers which definition ids were imported from each git repository, so a later re-import
 * can prune (archive) definitions that have since been removed from that repo. Because it is
 * keyed by repository, pruning only ever touches git-imported definitions — never ones loaded
 * from the classpath or authored by hand.
 *
 * <p>{@code namespace} separates artifact kinds ({@code "workflow"}, {@code "form"},
 * {@code "rule"}) that may share one backing store.
 */
public interface ImportedDefinitionsRegistry {

    /** Ids recorded as imported from this repository on the previous import (never null). */
    Set<String> idsFor(String namespace, String repositoryUrl);

    /** Replaces the recorded id set for this repository with the ids of the latest import. */
    void replace(String namespace, String repositoryUrl, Set<String> ids);

    /**
     * The sources whose last import recorded {@code id} — who owns a definition. Used by the deployment
     * API to refuse deploying over a definition a directory or git source manages. An implementation
     * that cannot answer returns an empty set (the default), which means "no source is known to hold it".
     */
    default Set<String> sourcesHolding(String namespace, String id) {
        return Set.of();
    }

    /**
     * Moves what {@code formerKey} recorded onto {@code key} (merged with what {@code key} already has)
     * and empties {@code formerKey} — for a source whose key changed, so its next import still prunes
     * what was removed meanwhile. A no-op when {@code formerKey} records nothing or is {@code key}.
     */
    default void moveSource(String namespace, String formerKey, String key) {
        if (formerKey == null || formerKey.equals(key)) {
            return;
        }
        var former = idsFor(namespace, formerKey);
        if (former.isEmpty()) {
            return;
        }
        var merged = new java.util.LinkedHashSet<>(idsFor(namespace, key));
        merged.addAll(former);
        replace(namespace, key, merged);
        replace(namespace, formerKey, Set.of());
    }
}
