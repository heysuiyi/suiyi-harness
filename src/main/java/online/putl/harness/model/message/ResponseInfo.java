package online.putl.harness.model.message;

import java.util.Map;
import java.util.Optional;

/** Origin and private protocol data for one assistant response. Signatures index the original content blocks. */
public record ResponseInfo(Optional<String> provider, Optional<String> api, Optional<String> model,
                           Optional<String> responseId, Optional<String> errorMessage, Map<Integer, String> signatures) {
    private static final ResponseInfo UNKNOWN = new ResponseInfo(Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.empty(), Optional.empty(), Map.of());

    public ResponseInfo {
        if (provider.map(String::isBlank).orElse(false) || api.map(String::isBlank).orElse(false)
                || model.map(String::isBlank).orElse(false) || responseId.map(String::isBlank).orElse(false)
                || errorMessage.map(String::isBlank).orElse(false)) {
            throw new IllegalArgumentException("Empty response field");
        }
        signatures = Map.copyOf(signatures);
        if (!signatures.isEmpty() && (provider.isEmpty() || api.isEmpty() || model.isEmpty())) {
            throw new IllegalArgumentException("Block signatures require a provider, API and model");
        }
        signatures.forEach((index, signature) -> {
            if (index < 0 || signature.isBlank()) throw new IllegalArgumentException("Invalid block signature");
        });
    }

    public static ResponseInfo unknown() { return UNKNOWN; }

    public static ResponseInfo of(String provider, String model) {
        return new ResponseInfo(Optional.of(provider), Optional.empty(), Optional.of(model), Optional.empty(),
                Optional.empty(), Map.of());
    }

    public ResponseInfo withError(String message) {
        return new ResponseInfo(provider, api, model, responseId, Optional.of(message), signatures);
    }

    /** Adapters must only replay opaque data on the matching route. */
    public boolean matches(String provider, String api, String model) {
        return this.provider.filter(provider::equals).isPresent() && this.api.filter(api::equals).isPresent()
                && this.model.filter(model::equals).isPresent();
    }

    @Override public String toString() { return "ResponseInfo[redacted]"; }
}
