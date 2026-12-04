package org.thehill.hill175.replay;

import org.bukkit.entity.Player;
import org.thehill.hill175.competition.CompetitionModule;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** A private replay label, never an identity lookup by display name. No identity state is stored here. */
record ReplayIdentity(UUID profile, String name) {
    static UUID profileId(String participantKey) {
        return UUID.nameUUIDFromBytes(("hill175-build-replay:v1:" + participantKey).getBytes(StandardCharsets.UTF_8));
    }

    static String currentKey(CompetitionModule competition, Player player) {
        if (!competition.isAuthenticated(player)) return null;
        String key = competition.participantKey(player);
        // A lease can expire between isAuthenticated and participantKey.
        return competition.usesMicrosoftAuthentication() && !key.startsWith("entra:") ? null : key;
    }

    static ReplayIdentity current(CompetitionModule competition, Player player) {
        String key = currentKey(competition, player);
        if (key == null) return null;
        String name = competition.usesMicrosoftAuthentication() ? competition.displayName(key) : player.getName();
        // Do not lose the incident, or substitute a transport handle, if a stored label is unsafe.
        return new ReplayIdentity(profileId(key), validLabel(name) ? name : "Unavailable replay name");
    }

    static boolean validLabel(String name) {
        // The verifier permits up to 100 Unicode code points, not 100 UTF-16 units.
        return name != null && name.length() <= 200 && !name.isBlank() && name.codePointCount(0, name.length()) <= 100
                && name.codePoints().noneMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                || Character.getType(c) == Character.SURROGATE || c == 0x00a7 || c == 0x2028 || c == 0x2029);
    }
}
