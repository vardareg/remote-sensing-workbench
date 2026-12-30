package tr.edu.iyte.gradplatform.execution;

/** A claimed job cannot proceed from its persisted plan and stage bindings. */
final class ExecutionInvariant extends IllegalStateException {
    ExecutionInvariant(String message) {
        super(message);
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new ExecutionInvariant(message);
        }
    }
}
