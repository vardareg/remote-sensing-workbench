package tr.edu.iyte.gradplatform.model;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;

/** Dates come only from inspected products. These fields also determine the canonical TIFF header. */
public record AcquisitionPair(LocalDate before, LocalDate after, String beforeProduct, String afterProduct,
                              String role, String order) {
    public AcquisitionPair {
        if (!before.isBefore(after) || beforeProduct.isBlank() || afterProduct.isBlank()
                || !Set.of("before", "after", "difference").contains(role)
                || !Set.of("before - after", "after - before").contains(order)) {
            throw new IllegalArgumentException("Expected an ordered pair of distinct acquisition dates.");
        }
    }

    public static LocalDate date(ProductMetadata product) {
        return product.acquiredAt().atZone(ZoneOffset.UTC).toLocalDate();
    }

    public static void validate(ProductMetadata first, ProductMetadata second) {
        if (first.version() != second.version()) {
            throw new IllegalArgumentException("Choose two Sentinel-2 L2A products or two Landsat 8/9 Collection 2 Level-2 products.");
        }
        if (date(first).equals(date(second))) {
            throw new IllegalArgumentException("Choose two different acquisition dates (UTC).");
        }
    }

    public boolean matches(String band) {
        return band.equals("dNBR") ? order.equals("before - after")
                : Set.of("deltaNDVI", "deltaNDWI", "deltaNDMI").contains(band) && order.equals("after - before");
    }

    public AcquisitionPair as(String nextRole) {
        return new AcquisitionPair(before, after, beforeProduct, afterProduct, nextRole, order);
    }

    public static AcquisitionPair from(Map<String, String> facts) {
        if (!facts.containsKey("timeRole")) return null;
        return new AcquisitionPair(LocalDate.parse(facts.get("beforeDate")), LocalDate.parse(facts.get("afterDate")),
                facts.get("beforeProduct"), facts.get("afterProduct"), facts.get("timeRole"), facts.get("order"));
    }

    public Map<String, String> facts() {
        return Map.of("beforeDate", before.toString(), "afterDate", after.toString(), "beforeProduct", beforeProduct,
                "afterProduct", afterProduct, "timeRole", role, "order", order);
    }
}
