package org.thehill.hill175.auth.sso;

import java.time.Instant;
import org.thehill.hill175.access.ServerRole;

public record VerifiedSession(String participantKey, String displayName, Instant expiresAt, ServerRole role, Origin origin) {
    public enum Origin { IDENTITY, PLAYER_PASSWORD, PASSWORD_SETUP, ADMIN_PASSWORD, ADMIN_GRANT }

    public boolean viaPassword() { return origin == Origin.PLAYER_PASSWORD; }

    public VerifiedSession afterPasswordSetup() {
        return new VerifiedSession(participantKey, displayName, expiresAt, role, Origin.PASSWORD_SETUP);
    }

    public boolean renewablePlayer() { return role == ServerRole.PLAYER; }

    /** The same identity and role with a different end of validity, such as a renewed lease. */
    public VerifiedSession withExpiry(Instant newExpiresAt) {
        return new VerifiedSession(participantKey, displayName, newExpiresAt, role, origin);
    }

    public VerifiedSession(String participantKey, String displayName, Instant expiresAt, ServerRole role) {
        this(participantKey, displayName, expiresAt, role, Origin.IDENTITY);
    }

    public static VerifiedSession passwordLogin(String participantKey, String displayName, Instant expiresAt) {
        return new VerifiedSession(participantKey, displayName, expiresAt, ServerRole.PLAYER, Origin.PLAYER_PASSWORD);
    }

    public static VerifiedSession administrator(java.util.UUID playerId, String gameName) {
        return new VerifiedSession("game:" + playerId, gameName, Instant.MAX, ServerRole.ADMINISTRATOR, Origin.ADMIN_PASSWORD);
    }

    public VerifiedSession(String participantKey, String displayName, Instant expiresAt) {
        this(participantKey, displayName, expiresAt, ServerRole.PLAYER);
    }
}
