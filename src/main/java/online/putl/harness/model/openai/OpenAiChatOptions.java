package online.putl.harness.model.openai;

import online.putl.harness.model.ModelCapabilities;

import java.util.Objects;

/** Configure once per route. Data about the protocol belongs here, not in the user's prompt. */
public record OpenAiChatOptions(ModelCapabilities capabilities, boolean includeStreamUsage,
                                boolean useLegacyMaxTokens) {
    public OpenAiChatOptions { Objects.requireNonNull(capabilities); }

    public static OpenAiChatOptions defaults() {
        return new OpenAiChatOptions(new ModelCapabilities(true, true, true, false), true, false);
    }

    OpenAiChatOptions withCapabilities(ModelCapabilities value) {
        return new OpenAiChatOptions(value, includeStreamUsage, useLegacyMaxTokens);
    }
}
