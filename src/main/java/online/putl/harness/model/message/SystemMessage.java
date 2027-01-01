package online.putl.harness.model.message;

import java.util.Objects;

/** Trusted instructions. A historical system message cannot grant tool permissions. */
public record SystemMessage(String content) implements Message {
    public SystemMessage { Objects.requireNonNull(content); }

    @Override public String toString() { return "SystemMessage[redacted]"; }
}
