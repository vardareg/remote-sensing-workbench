package tr.edu.iyte.gradplatform.execution;

import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

import tr.edu.iyte.gradplatform.artifact.ArtifactAccessException;
import tr.edu.iyte.gradplatform.artifact.ArtifactPublicationException;
import tr.edu.iyte.gradplatform.plugin.contract.PluginOutputException;
import tr.edu.iyte.gradplatform.plugin.contract.PluginUnavailableException;

/** Only these messages may cross the boundary from execution exceptions to stored diagnostics. */
enum FailureCode {
    PROCESS_INTERRUPTED("Startup detected an interruption of the previous execution."),
    EXECUTOR_ADMISSION_FAILED("The executor could not accept the job."),
    EXECUTION_INFRASTRUCTURE_FAILED("Execution storage is unavailable."),
    EXECUTION_INVARIANT_FAILED("The execution plan cannot proceed."),
    PLUGIN_OUTPUT_CONTRACT_FAILED("The plugin returned invalid outputs."),
    PLUGIN_UNAVAILABLE("The bound plugin is unavailable."),
    ARTIFACT_INTEGRITY_FAILED("Artifact integrity verification failed."),
    ARTIFACT_ACCESS_FAILED("The required artifact is unavailable."),
    ARTIFACT_PUBLICATION_FAILED("The stage output could not be published."),
    PLUGIN_EXECUTION_FAILED("Stage execution failed.");

    final String message;

    FailureCode(String message) {
        this.message = message;
    }

    static FailureCode classify(Exception failure) {
        return switch (failure) {
            case DataAccessException ignored -> EXECUTION_INFRASTRUCTURE_FAILED;
            case TransactionException ignored -> EXECUTION_INFRASTRUCTURE_FAILED;
            case ExecutionInvariant ignored -> EXECUTION_INVARIANT_FAILED;
            case PluginOutputException ignored -> PLUGIN_OUTPUT_CONTRACT_FAILED;
            case PluginUnavailableException ignored -> PLUGIN_UNAVAILABLE;
            case ArtifactPublicationException ignored -> ARTIFACT_PUBLICATION_FAILED;
            case ArtifactAccessException access -> switch (access.reason()) {
                case SIZE_MISMATCH, DIGEST_MISMATCH, CONFLICTING_REFERENCE, UNSUPPORTED_DIGEST ->
                        ARTIFACT_INTEGRITY_FAILED;
                default -> ARTIFACT_ACCESS_FAILED;
            };
            default -> PLUGIN_EXECUTION_FAILED;
        };
    }
}
