package online.putl.harness.model;

/** Generation failed before returning a terminal message. Causes may contain private provider data. */
public final class ModelException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    ModelException(Throwable cause) {
        super("Model generation failed", cause);
    }
}
