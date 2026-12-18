package cloud.dashaun.advisor.repository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import tools.jackson.databind.json.JsonMapper;

public final class StateFiles {

    private static final JsonMapper JSON = new JsonMapper();

    private StateFiles() {
    }

    public static <T> T read(Path path, Class<T> type) {
        if (Files.notExists(path)) {
            return null;
        }
        return JSON.readValue(path.toFile(), type);
    }

    public static void write(Path path, Object value) {
        try {
            Path pending = Files.createTempFile(path.getParent(), ".state-", ".tmp");
            try {
                JSON.writeValue(pending.toFile(), value);
                Files.move(pending, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
            finally {
                Files.deleteIfExists(pending);
            }
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

}
