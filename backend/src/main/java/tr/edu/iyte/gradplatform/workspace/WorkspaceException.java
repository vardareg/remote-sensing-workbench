package tr.edu.iyte.gradplatform.workspace;

public final class WorkspaceException extends RuntimeException {
    public final String code;

    public WorkspaceException(String code, String message) {
        super(message);
        this.code = code;
    }

    static WorkspaceException missing() {
        return new WorkspaceException("NOT_FOUND", "Resource not found. Refresh the list.");
    }
}
