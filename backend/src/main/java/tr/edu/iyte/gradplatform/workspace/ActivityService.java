package tr.edu.iyte.gradplatform.workspace;

import java.time.Instant;
import java.util.*;

import org.springframework.stereotype.Service;

@Service
public class ActivityService {
    public record Entry(String kind, String key, Instant time, String summary, Long revision,
                        String state, String provider, Map<String, String> inputs,
                        String failedStage, String failure, UUID replayedFrom) {
        @com.fasterxml.jackson.annotation.JsonProperty("actions")
        public List<String> actions() {
            return switch (kind) {
                case "versions" -> List.of("restore");
                case "runs" -> switch (state) {
                    case "SUCCEEDED" -> List.of("results", "replay");
                    case "FAILED" -> List.of("diagnostics", "fix", "replay");
                    default -> List.of("progress");
                };
                default -> List.of();
            };
        }
    }

    record Cursor(Instant time, String kind, String key) {}
    private static final Set<String> KINDS = Set.of("runs", "versions", "changes");
    private final ActivityRepository history;
    private final ProjectRunRepository runs;

    ActivityService(ActivityRepository history, ProjectRunRepository runs) {
        this.history = history;
        this.runs = runs;
    }

    public Page<Entry> list(UUID project, String kind, String cursor, int limit) {
        if (!kind.equals("all") && !KINDS.contains(kind)) {
            throw new WorkspaceException("INVALID_KIND", "Choose all, runs, versions or changes.");
        }
        Page.Cursor.parse(null, limit);
        runs.requireProject(project);
        String scope = project + "," + kind + ",";
        var after = new Cursor(null, "", "");
        if (cursor != null) {
            try {
                if (!cursor.startsWith(scope)) throw new IllegalArgumentException();
                var parts = cursor.substring(scope.length()).split(",", -1);
                if (parts.length != 3 || !KINDS.contains(parts[1])
                        || !(kind.equals("all") || kind.equals(parts[1]))) throw new IllegalArgumentException();
                if (parts[1].equals("versions")) {
                    if (Long.parseLong(parts[2]) < 1) throw new IllegalArgumentException();
                } else UUID.fromString(parts[2]);
                var time = Instant.parse(parts[0]);
                if (time.isBefore(Instant.EPOCH) || time.isAfter(Instant.parse("9999-12-31T23:59:59Z"))) {
                    throw new IllegalArgumentException();
                }
                after = new Cursor(time, parts[1], parts[2]);
            } catch (RuntimeException invalid) {
                throw new WorkspaceException("INVALID_CURSOR", "Restart from the first page.");
            }
        }
        var entries = history.list(project, kind, after, limit);
        if (entries.size() <= limit) return new Page<>(entries, null);
        var last = entries.get(limit - 1);
        return new Page<>(entries.subList(0, limit), scope + last.time() + "," + last.kind() + "," + last.key());
    }
}
