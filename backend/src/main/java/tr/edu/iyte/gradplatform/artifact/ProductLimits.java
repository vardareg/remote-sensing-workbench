package tr.edu.iyte.gradplatform.artifact;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Shared bounds for original stored ZIP and uncompressed TAR deliveries. */
@Component
public record ProductLimits(
        @Value("${iyte.products.max-bytes}") long maxBytes,
        @Value("${iyte.products.members}") int members,
        @Value("${iyte.products.expanded-bytes}") long expandedBytes,
        @Value("${iyte.products.reserve-bytes}") long reserveBytes) {
    // One selected JP2 or TIFF plus the decoded display file and temporary bookkeeping.
    static final long INSPECTION_BYTES = 258L << 20;

    public ProductLimits {
        if (maxBytes < 1 || maxBytes > 0xffffffffL || members < 1 || members > 4096
                || expandedBytes < 1 || reserveBytes < 0 || reserveBytes > Long.MAX_VALUE - maxBytes - INSPECTION_BYTES) {
            throw new IllegalArgumentException("Invalid satellite package limits");
        }
    }
}
