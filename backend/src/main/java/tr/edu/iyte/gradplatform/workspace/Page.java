package tr.edu.iyte.gradplatform.workspace;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

public record Page<T>(List<T> items, String nextCursor) {
    record Cursor(Instant time, UUID id) {
        Timestamp timestamp() {
            return time == null ? null : Timestamp.from(time);
        }

        static Cursor parse(String cursor, int limit) {
            if (limit < 1 || limit > 100) {
                throw new WorkspaceException("INVALID_LIMIT", "Choose a page size between 1 and 100.");
            }
            if (cursor == null) return new Cursor(null, null);
            try {
                String[] parts = cursor.split(",", 2);
                Instant time = Instant.parse(parts[0]);
                if (time.isBefore(Instant.EPOCH) || time.isAfter(Instant.parse("9999-12-31T23:59:59Z"))) {
                    throw new IllegalArgumentException();
                }
                return new Cursor(time, UUID.fromString(parts[1]));
            } catch (RuntimeException invalid) {
                throw new WorkspaceException("INVALID_CURSOR", "Restart from the first page.");
            }
        }
    }

    static <T> Page<T> of(List<T> rows, int limit, Function<T, Instant> time, Function<T, UUID> id) {
        if (rows.size() <= limit) return new Page<>(rows, null);
        T last = rows.get(limit - 1);
        return new Page<>(rows.subList(0, limit), time.apply(last) + "," + id.apply(last));
    }
}
