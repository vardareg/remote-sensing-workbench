package tr.edu.iyte.gradplatform.artifact;

public record PreviewParams(String band, String r, String g, String b, boolean sharedStretch) {
    public static final class InvalidPreviewParamException extends RuntimeException {
        private final String code;

        public InvalidPreviewParamException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    public boolean hasComposite() {
        return r != null || g != null || b != null;
    }

    public boolean hasCustomSelection() {
        return band != null || hasComposite() || sharedStretch;
    }

    public static PreviewParams parse(String band, String r, String g, String b, String stretch) {
        boolean sharedStretch = switch (stretch == null ? "band" : stretch) {
            case "band", "per-band" -> false;
            case "shared" -> true;
            default -> throw new InvalidPreviewParamException(
                    "INVALID_STRETCH", "Invalid stretch mode. Use band or shared.");
        };
        boolean hasComposite = r != null || g != null || b != null;
        if (band != null && hasComposite) {
            throw new InvalidPreviewParamException(
                    "INVALID_BAND", "Specify either band or r, g and b channels.");
        }
        if (hasComposite && (r == null || g == null || b == null)) {
            throw new InvalidPreviewParamException(
                    "INVALID_BAND", "Specify all three r, g and b bands.");
        }
        return new PreviewParams(band, r, g, b, sharedStretch);
    }
}
