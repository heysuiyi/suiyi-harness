package online.putl.example.coding;

import java.io.IOException;
import java.util.regex.Pattern;

/** A small guard against accidental disclosure, not a general secret scanner. */
final class Secrets {
    private static final Pattern MATERIAL = Pattern.compile(
            "-----BEGIN [A-Z ]*PRIVATE KEY-----|\\b(?:sk-|gh[pousr]_|github_pat_)[\\w-]{16,}"
                    + "|(?i:\\b(?:password|access[_-]?token|api[_-]?key)\\s*[:=]\\s*['\"]?[\\w./+=-]{12,})");
    private final String key;

    Secrets(String key) { this.key = key; }

    String check(String text) throws IOException {
        if ((key != null && !key.isBlank() && text.contains(key)) || MATERIAL.matcher(text).find())
            throw new IOException("Possible credentials. Content withheld.");
        return text;
    }
}
