package io.mateu.workflow.input;

/**
 * The business keys only the engine may give a process.
 *
 * <p>A PROCESS step finds its child by business key and by nothing else: the child of step execution
 * {@code X} is the process whose key is {@code parent:X} (then {@code parent:X#2}, … when the step
 * runs it again). So whoever holds that key <em>is</em> the child, as far as the step can tell. A
 * caller who started any process under {@code parent:X} before the step ran had the step attach to
 * it — the real child was never started, the step waited on a process that would never report to
 * it, and cancelling the parent cancelled the caller's process as its child.
 *
 * <p>The namespace is therefore refused at every door a key comes in through from outside — the REST
 * API, the MCP tools, the console, a synchronous invocation, an update-with-start, an event trigger's
 * rendered key, a creation request on the upstream channel that does not come from the step the key
 * names. Compared without regard to case, because the stores that compare keys that way would let
 * {@code Parent:X} take the place of {@code parent:X}.
 *
 * <p>The keys that start with {@link #EVENT_RECEIPT_PREFIX} are no process's: a sharded fleet notes under them, beside
 * the shard of each business key, which events were used.
 */
public final class ReservedBusinessKeys {

    /** What the business key of every child of a PROCESS step starts with. */
    public static final String CHILD_PREFIX = "parent:";

    /** What the keys under which a sharded fleet notes the events it used start with. */
    public static final String EVENT_RECEIPT_PREFIX = "ec:event-receipt:";

    private ReservedBusinessKeys() {
    }

    /** Whether {@code businessKey} is in a namespace the engine keeps for itself. */
    public static boolean isReserved(String businessKey) {
        return startsWith(businessKey, CHILD_PREFIX) || startsWith(businessKey, EVENT_RECEIPT_PREFIX);
    }

    private static boolean startsWith(String businessKey, String prefix) {
        return businessKey != null && businessKey.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    /** Why a {@linkplain #isReserved reserved} key is refused, to go after the key's name. */
    public static String reason(String businessKey) {
        return startsWith(businessKey, CHILD_PREFIX)
                ? "must not start with '" + CHILD_PREFIX
                        + "': the engine keeps those keys for the child processes of PROCESS steps"
                : "must not start with '" + EVENT_RECEIPT_PREFIX + "': the engine keeps those keys for itself";
    }

    /**
     * Refuses a caller's business key that is in the engine's namespace; {@code null} and anything
     * else pass.
     *
     * @throws InputLimits.InputRejectedException a reserved key
     */
    public static void refuseReserved(String businessKey) {
        if (isReserved(businessKey)) {
            throw new InputLimits.InputRejectedException("businessKey " + reason(businessKey));
        }
    }

    /**
     * The same for a creation request that says which PROCESS step execution it starts a child of: the
     * one reserved key it may carry is that step's.
     *
     * @throws InputLimits.InputRejectedException a reserved key that is not the named step's
     */
    public static void refuseReservedUnlessChildOf(String businessKey, String parentStepExecutionId) {
        if (parentStepExecutionId != null && !parentStepExecutionId.isBlank()
                && (CHILD_PREFIX + parentStepExecutionId).equals(businessKey)) {
            return;
        }
        refuseReserved(businessKey);
    }
}
