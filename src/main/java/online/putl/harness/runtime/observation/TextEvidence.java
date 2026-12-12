package online.putl.harness.runtime.observation;

/**
 * Host-attested verbatim text. Resource [start, end) appears at offset in the tool output.
 * All offsets count UTF-16 units. A span says nothing about text outside its boundaries.
 */
public record TextEvidence(String resource, String version, String representation, int start, int end, int offset) {
    public TextEvidence {
        if (resource.isBlank() || version.isBlank() || representation.isBlank()
                || start < 0 || end <= start || offset < 0 || end - start > Integer.MAX_VALUE - offset) {
            throw new IllegalArgumentException("Invalid text evidence");
        }
    }

    void validate(String text) {
        int limit = offset + (end - start);
        if (limit > text.length() || splitsPair(text, offset) || splitsPair(text, limit)) {
            throw new IllegalArgumentException("Invalid evidence boundaries in tool output");
        }
    }

    private static boolean splitsPair(String text, int index) {
        return index > 0 && index < text.length()
                && Character.isSurrogatePair(text.charAt(index - 1), text.charAt(index));
    }
}
