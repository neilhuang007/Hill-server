package org.thehill.hill175.blueprint;

import java.io.IOException;
import java.nio.file.Path;

public record BlueprintExport(long revision, Path folder) {
    public static BlueprintExport current(Path blueprintState) throws IOException {
        var pointer = BlueprintFiles.readProperties(blueprintState.resolve("current.properties"));
        long revision = Long.parseLong(pointer.getProperty("revision"));
        if (revision < 0) throw new IOException("Invalid accepted revision.");
        Path export = BlueprintFiles.child(blueprintState.resolve("exports"), pointer.getProperty("export"));
        BlueprintWorldFiles.validateWorld(export);
        return new BlueprintExport(revision, export);
    }
}
