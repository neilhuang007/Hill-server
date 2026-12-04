package org.thehill.hill175.auth.sso;

import java.time.Instant;
import org.thehill.hill175.access.ServerRole;

public record VerifiedSession(String participantKey, String displayName, Instant expiresAt, ServerRole role, Origin origin) {
    public enum Origin { MICROSOFT, LOCAL_OPERATOR }
    public boolean localOperator() { return origin == Origin.LOCAL_OPERATOR; }

    public VerifiedSession(String participantKey, String displayName, Instant expiresAt, ServerRole role) {
        this(participantKey, displayName, expiresAt, role, Origin.MICROSOFT);
    }
    public VerifiedSession(String participantKey, String displayName, Instant expiresAt) {
        this(participantKey, displayName, expiresAt, ServerRole.PLAYER);
    }
}
