package tr.edu.iyte.gradplatform.artifact;

/** Only stable diagnostics cross the inspection boundary. */
public final class UnsupportedProduct extends RuntimeException {
    public UnsupportedProduct(String code) {
        super(code);
    }

    static void require(boolean valid, String code) {
        if (!valid) throw new UnsupportedProduct(code);
    }
}
