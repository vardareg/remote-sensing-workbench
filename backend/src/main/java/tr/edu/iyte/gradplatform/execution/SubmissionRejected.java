package tr.edu.iyte.gradplatform.execution;

import java.util.List;

import tr.edu.iyte.gradplatform.workflow.WorkflowValidator.Issue;

public final class SubmissionRejected extends RuntimeException {
    private final List<Issue> issues;

    SubmissionRejected(List<Issue> issues) {
        super(issues.getFirst().message());
        this.issues = List.copyOf(issues);
    }

    SubmissionRejected(String code, String location, String message) {
        this(List.of(new Issue(code, location, message)));
    }

    public List<Issue> issues() {
        return issues;
    }
}
