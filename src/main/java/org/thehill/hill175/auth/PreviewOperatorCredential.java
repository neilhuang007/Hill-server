package org.thehill.hill175.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

record PreviewOperatorCredential(UUID account, String salt, String verifier) {
    static Optional<PreviewOperatorCredential> read(Path file) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 256) return Optional.empty();
            if (Files.getFileStore(file).supportsFileAttributeView("posix")
                    && Files.getPosixFilePermissions(file).stream().anyMatch(permission ->
                    permission != PosixFilePermission.OWNER_READ && permission != PosixFilePermission.OWNER_WRITE)) return Optional.empty();
            List<String> lines = Files.readAllLines(file, StandardCharsets.US_ASCII);
            if (lines.size() != 3) return Optional.empty();
            UUID account = UUID.fromString(lines.get(0));
            if (!account.toString().equals(lines.get(0)) || account.version() != 4
                    || Base64.getDecoder().decode(lines.get(1)).length != 16
                    || Base64.getDecoder().decode(lines.get(2)).length != 32) return Optional.empty();
            return Optional.of(new PreviewOperatorCredential(account, lines.get(1), lines.get(2)));
        } catch (IOException | IllegalArgumentException | SecurityException unavailable) {
            return Optional.empty();
        }
    }

    boolean matches(char[] password) {
        return new PasswordHasher().verify(password, salt, verifier, PasswordHasher.DEFAULT_ITERATIONS);
    }

    @Override public String toString() { return "PreviewOperatorCredential[redacted]"; }
}
