package online.putl.harness.model.content;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ContentBlockTest {
    @Test void imageRetainsOnlyASnapshotOfTheSource(@TempDir Path directory) throws IOException {
        var file = directory.resolve("sample.png");
        byte[] data = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
        Files.write(file, data);
        var image = ImageBlock.from(file);
        assertEquals(ImageBlock.from(data, "image/png"), image);
        data[0] = 0;
        Files.write(file, data);
        image.bytes()[0] = 0;
        assertEquals(ImageBlock.base64("image/png", "iVBORw0KGgo="), image);
        assertFalse(image.toString().contains(image.data()));
    }

    @Test void malformedImagesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> ImageBlock.base64("text/plain", "YQ=="));
        assertThrows(IllegalArgumentException.class, () -> ImageBlock.base64("image/png", "not base64!"));
        assertThrows(IllegalArgumentException.class, () -> ImageBlock.from(new byte[0], "image/png"));
    }

    @Test void malformedArgumentsNeverBecomeAnEmptyButExecutableObject() {
        var invalid = ToolCallBlock.invalid("same", "read", "private input");
        var valid = new ToolCallBlock("same", "read", JsonObject.empty());
        assertEquals(Optional.of("private input"), invalid.argumentsError());
        assertTrue(invalid.parsedArguments().isEmpty());
        var failure = assertThrows(IllegalStateException.class, invalid::arguments);
        assertFalse(failure.getMessage().contains("private"));
        assertFalse(invalid.toString().contains("private"));
        assertEquals(JsonObject.empty(), valid.arguments());
        assertTrue(valid.argumentsError().isEmpty());
        assertThrows(IllegalArgumentException.class, () ->
                new ToolCallBlock("same", "read", valid.parsedArguments(), invalid.argumentsError()));
        assertThrows(IllegalArgumentException.class, () -> ToolCallBlock.invalid("same", "read", " "));
        assertThrows(IllegalArgumentException.class, () -> new ToolCallBlock("", "read", JsonObject.empty()));
    }
}
