package org.thehill.hill175.blueprint;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BlueprintFilesTest {
    @TempDir Path folder;

    @Test
    void aFileThatChangesDuringACopyIsDetected() throws Exception {
        Path region = folder.resolve("r.0.0.mca");
        Files.write(region, new byte[]{1, 2, 3});
        var stamps = new BlueprintFiles.Stamps();
        stamps.record(region);

        assertDoesNotThrow(stamps::verifyUnchanged);

        Files.write(region, new byte[]{1, 2, 3, 4});
        assertThrows(BlueprintFiles.ChangedWhileCopying.class, stamps::verifyUnchanged);
    }

    @Test
    void aRewriteWithTheSameSizeIsDetectedByItsTime() throws Exception {
        Path region = folder.resolve("r.0.1.mca");
        Files.write(region, new byte[]{1, 2, 3});
        Files.setLastModifiedTime(region, FileTime.fromMillis(1_000_000));
        var stamps = new BlueprintFiles.Stamps();
        stamps.record(region);

        Files.write(region, new byte[]{9, 9, 9});
        Files.setLastModifiedTime(region, FileTime.fromMillis(2_000_000));

        assertThrows(BlueprintFiles.ChangedWhileCopying.class, stamps::verifyUnchanged);
    }

    @Test
    void aQuietFolderIsCopiedWhole() throws Exception {
        Path source = Files.createDirectories(folder.resolve("source/region"));
        Files.write(source.resolve("r.0.0.mca"), new byte[]{5, 6, 7});
        Files.write(folder.resolve("source/level.dat"), new byte[]{8});
        Path target = folder.resolve("copy");

        BlueprintFiles.copyTree(folder.resolve("source"), target);

        assertEquals(3, Files.readAllBytes(target.resolve("region/r.0.0.mca")).length);
        assertEquals(1, Files.readAllBytes(target.resolve("level.dat")).length);
    }

    @Test
    void aCopyThatFindsATornFileLeavesNoHalfFinishedWorldBehind() throws Exception {
        Path source = Files.createDirectories(folder.resolve("world/region"));
        Files.write(source.resolve("r.0.0.mca"), new byte[8192]);
        Files.write(folder.resolve("world/level.dat"), new byte[]{1});
        Path target = folder.resolve("export");
        BlueprintFiles.Stamps stamps = new BlueprintFiles.Stamps();
        BlueprintFiles.copyTree(folder.resolve("world"), folder.resolve("staged"), stamps);
        Files.write(source.resolve("r.0.0.mca"), new byte[8193]);

        assertThrows(BlueprintFiles.ChangedWhileCopying.class, stamps::verifyUnchanged);
        assertEquals(false, Files.exists(target));
    }
}
