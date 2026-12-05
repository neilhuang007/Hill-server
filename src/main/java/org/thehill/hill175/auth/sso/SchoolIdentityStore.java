package org.thehill.hill175.auth.sso;

import com.nimbusds.jose.util.JSONObjectUtils;
import org.thehill.hill175.auth.PasswordHasher;
import org.thehill.hill175.auth.PasswordHasher.PasswordRecord;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** One process owns this private file. Links, names and game credentials share one atomic snapshot. */
final class SchoolIdentityStore implements AutoCloseable {
    private static final int MAX_ACCOUNTS = 50_000;
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private final Path file;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private volatile Snapshot snapshot = new Snapshot(Map.of(), Map.of(), Map.of());
    private volatile boolean closed;
    private volatile boolean writeFailed;

    SchoolIdentityStore(Path path) throws IOException {
        file = path.toAbsolutePath().normalize();
        Files.createDirectories(file.getParent());
        Path lockPath = file.resolveSibling(file.getFileName() + ".lock");
        lockChannel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock acquired;
        try {
            restrict(lockPath);
            acquired = lockChannel.tryLock();
            if (acquired == null) throw new IOException("School identity store is already in use.");
        } catch (RuntimeException | IOException exception) {
            lockChannel.close();
            throw new IOException("School identity store is already in use.");
        }
        lock = acquired;
        try {
            if (!Files.notExists(file)) load();
        } catch (Exception exception) {
            close();
            throw new IOException("School identity store is invalid; restore the protected backup before starting.");
        }
    }

    private void load() throws Exception {
        if (Files.size(file) > MAX_BYTES) throw new IOException("Identity store size limit exceeded.");
        Map<String, Object> data = JSONObjectUtils.parse(Files.readString(file));
        int version = integer(data.get("version"));
        if (version != 1 && version != 2) throw new IOException("Unsupported identity format.");
        Map<String, String> loadedNames = strings(JSONObjectUtils.getJSONObject(data, "participants"));
        Map<String, String> loadedLinks = strings(JSONObjectUtils.getJSONObject(data, "gameAccounts"));
        for (var entry : loadedNames.entrySet()) {
            validateParticipant(entry.getKey());
            String name = MicrosoftTokenVerifier.sanitizeName(entry.getValue());
            if (version == 1) entry.setValue(name);
            else if (!name.equals(entry.getValue())) throw new IOException();
        }
        for (var entry : loadedLinks.entrySet()) {
            GameIdentity.validate(entry.getKey());
            if (!loadedNames.containsKey(entry.getValue())) throw new IOException();
        }
        if (loadedNames.size() > MAX_ACCOUNTS || loadedLinks.size() > MAX_ACCOUNTS) throw new IOException();
        // Version 1 grants no password access, even for an already-verified link.
        Map<String, PasswordRecord> credentials = new HashMap<>();
        if (version == 2) {
            for (var entry : JSONObjectUtils.getJSONObject(data, "credentials").entrySet()) {
                if (!loadedLinks.containsKey(entry.getKey()) || !(entry.getValue() instanceof Map<?, ?> fields)
                        || fields.size() != 3 || !(fields.get("salt") instanceof String salt)
                        || !(fields.get("hash") instanceof String hash)) throw new IOException();
                var record = new PasswordRecord(salt, hash, integer(fields.get("iterations")));
                validatePasswordRecord(record);
                credentials.put(entry.getKey(), record);
            }
        }
        snapshot = new Snapshot(Map.copyOf(loadedNames), Map.copyOf(loadedLinks), Map.copyOf(credentials));
        restrict(file);
    }

    void link(String gameIdentity, SchoolIdentity identity, int cap) {
        link(gameIdentity, identity, cap, () -> { });
    }

    synchronized void link(String gameIdentity, SchoolIdentity identity, int cap, Runnable beforeReplace) {
        ensureAvailable();
        GameIdentity.validate(gameIdentity);
        validateParticipant(identity.participantKey());
        if (!MicrosoftTokenVerifier.sanitizeName(identity.displayName()).equals(identity.displayName())) {
            throw new IllegalArgumentException("Invalid school display name.");
        }
        Snapshot current = snapshot;
        String existing = current.links.get(gameIdentity);
        if (existing != null && !existing.equals(identity.participantKey())) {
            throw new SsoException("This game account is linked to another Hill participant. Contact the event staff.");
        }
        if (existing == null && current.links.values().stream().filter(identity.participantKey()::equals).count() >= cap) {
            throw new SsoException("This Hill account has reached the linked game account limit. Contact the event staff.");
        }
        if (existing == null && current.links.size() >= MAX_ACCOUNTS) throw new SsoException("Identity storage limit reached. Contact event staff.");
        if (existing != null && identity.displayName().equals(current.names.get(existing))) return;
        Map<String, String> updatedNames = new HashMap<>(current.names);
        Map<String, String> updatedLinks = new HashMap<>(current.links);
        updatedNames.put(identity.participantKey(), identity.displayName());
        updatedLinks.put(gameIdentity, identity.participantKey());
        commit(new Snapshot(Map.copyOf(updatedNames), Map.copyOf(updatedLinks), current.credentials), beforeReplace);
    }

    synchronized void savePassword(String gameIdentity, String participantKey, PasswordRecord password,
                                   boolean replaceExisting, Runnable beforeReplace) {
        ensureAvailable();
        Snapshot current = snapshot;
        if (!participantKey.equals(current.links.get(gameIdentity))) {
            throw new SsoException("A fresh school verification for this game account is required.");
        }
        if (!replaceExisting && current.credentials.containsKey(gameIdentity)) {
            throw new SsoException("A password is already set. Use the password reset option to replace it.");
        }
        validatePasswordRecord(password);
        Map<String, PasswordRecord> updated = new HashMap<>(current.credentials);
        updated.put(gameIdentity, password);
        commit(new Snapshot(current.names, current.links, Map.copyOf(updated)), beforeReplace);
    }

    private void commit(Snapshot updated, Runnable beforeReplace) {
        try {
            persist(updated, beforeReplace);
        } catch (SsoException exception) {
            // Admission/expiry vetoes happen before the rename; the store is still usable.
            throw exception;
        } catch (IOException | RuntimeException exception) {
            // Rename may have completed before a directory flush failed. Never retry using an
            // uncertain in-memory snapshot: that could overwrite an association already on disk.
            writeFailed = true;
            throw new SsoException("School identity changes could not be saved. Contact event staff to review storage and restart the server.");
        }
        snapshot = updated;
    }

    void ensureAvailable() {
        if (closed || writeFailed) throw new SsoException("School identity storage is unavailable. Contact event staff.");
    }

    Optional<String> nameLookup(String participantKey) { return Optional.ofNullable(snapshot.names.get(participantKey)); }
    Optional<String> participantLookup(String gameIdentity) {
        ensureAvailable();
        return Optional.ofNullable(snapshot.links.get(gameIdentity));
    }

    GameCredential credentialLookup(String gameIdentity) {
        ensureAvailable();
        Snapshot current = snapshot;
        PasswordRecord password = current.credentials.get(gameIdentity);
        if (password == null) return null;
        String participant = current.links.get(gameIdentity);
        return new GameCredential(participant, current.names.get(participant), password);
    }

    private void persist(Snapshot updated, Runnable beforeReplace) throws IOException {
        Map<String, Map<String, Object>> credentials = new HashMap<>();
        updated.credentials.forEach((game, password) -> credentials.put(game, Map.of(
                "salt", password.saltBase64(), "hash", password.hashBase64(), "iterations", password.iterations())));
        String json = JSONObjectUtils.toJSONString(Map.of("version", 2, "participants", updated.names,
                "gameAccounts", updated.links, "credentials", credentials));
        ByteBuffer bytes = java.nio.charset.StandardCharsets.UTF_8.encode(json);
        if (bytes.remaining() > MAX_BYTES) throw new IOException("Identity store size limit exceeded.");
        Path temporary = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".tmp");
        try {
            restrict(temporary);
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                while (bytes.hasRemaining()) output.write(bytes);
                output.force(true);
            }
            // Recheck the authorization after the slow work and before publishing credentials.
            beforeReplace.run();
            // No non-atomic fallback: a partial identity write must never admit a student.
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (Files.getFileStore(file.getParent()).supportsFileAttributeView("posix")) {
                try (FileChannel directory = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
                    directory.force(true);
                }
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static int integer(Object value) throws IOException {
        if (value instanceof Integer number) return number;
        if (value instanceof Long number && number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE) return number.intValue();
        throw new IOException();
    }

    private static void validatePasswordRecord(PasswordRecord record) {
        // This format only accepts the cost emitted by this PBKDF2 implementation.
        if (record.iterations() != PasswordHasher.DEFAULT_ITERATIONS
                || !canonicalBase64(record.saltBase64(), 16) || !canonicalBase64(record.hashBase64(), 32)) {
            throw new IllegalArgumentException("Invalid school credential record.");
        }
    }

    private static boolean canonicalBase64(String value, int length) {
        if (value == null || value.length() != ((length + 2) / 3) * 4) return false;
        try {
            byte[] decoded = Base64.getDecoder().decode(value);
            return decoded.length == length && Base64.getEncoder().encodeToString(decoded).equals(value);
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static void validateParticipant(String key) {
        String[] parts = key.split(":", -1);
        if (parts.length != 3 || !parts[0].equals("entra")
                || !SsoConfig.uuid(parts[1]).toString().equals(parts[1])
                || !SsoConfig.uuid(parts[2]).toString().equals(parts[2])) throw new IllegalArgumentException("Invalid participant key.");
    }

    private static Map<String, String> strings(Map<String, Object> source) throws IOException {
        Map<String, String> result = new HashMap<>();
        for (var entry : source.entrySet()) {
            if (!(entry.getValue() instanceof String value)) throw new IOException();
            result.put(entry.getKey(), value);
        }
        return result;
    }

    private static void restrict(Path path) throws IOException {
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        }
    }

    private record Snapshot(Map<String, String> names, Map<String, String> links,
                            Map<String, PasswordRecord> credentials) { }

    record GameCredential(String participantKey, String displayName, PasswordRecord password) { }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        lock.release();
        lockChannel.close();
    }
}
