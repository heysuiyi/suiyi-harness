package online.putl.harness.model.content;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.regex.Pattern;

/** Eager snapshot of an image. Data is plain base64, without a data URL prefix. */
public record ImageBlock(String mediaType, String data) implements DataBlock {
    private static final Pattern TYPE = Pattern.compile("image/[a-z0-9][a-z0-9!#$&^_.+-]*", Pattern.CASE_INSENSITIVE);

    public ImageBlock {
        if (mediaType == null || !TYPE.matcher(mediaType).matches()) {
            throw new IllegalArgumentException("Expected an image media type");
        }
        if (data.isEmpty()) throw new IllegalArgumentException("Missing image data");
        Base64.getDecoder().decode(data);
    }

    public static ImageBlock base64(String mediaType, String data) { return new ImageBlock(mediaType, data); }

    public static ImageBlock from(byte[] data, String mediaType) {
        return new ImageBlock(mediaType, Base64.getEncoder().encodeToString(data));
    }

    public static ImageBlock from(Path path) throws IOException {
        String type = Files.probeContentType(path);
        if (type == null || !TYPE.matcher(type).matches()) throw new IllegalArgumentException("Unknown image media type");
        return from(Files.readAllBytes(path), type);
    }

    public byte[] bytes() { return Base64.getDecoder().decode(data); }

    @Override public String toString() { return "ImageBlock[redacted]"; }
}
