package org.thehill.hill175.minigames.transport;

import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

/** Immutable handoff from one authenticated hub cohort to one backend process. */
record MatchRoster(UUID backend, String game, long expires, List<Member> members) {
    static final long ARRIVAL_MILLIS = Duration.ofSeconds(40).toMillis();
    static final Set<String> GAMES = Set.of("spleef", "tnt_jump", "tnt_run", "block_party");

    MatchRoster {
        members = List.copyOf(members);
        if (!GAMES.contains(game) || members.size() < 2 || members.size() > 8
                || members.stream().map(Member::id).distinct().count() != members.size()
                || members.stream().map(Member::name).distinct().count() != members.size()) {
            throw new IllegalArgumentException("Invalid minigame roster");
        }
    }

    record Member(UUID id, String name, String xuid, String secret) {
        Member {
            if (name.isBlank() || name.length() > 32 || (xuid.isEmpty()
                    ? Base64.getDecoder().decode(secret).length != 32
                    : !xuid.matches("[0-9]{1,20}") || !secret.isEmpty())) {
                throw new IllegalArgumentException("Invalid minigame member");
            }
        }

        boolean accepts(UUID incomingId, String incomingXuid, boolean onlineMode,
                        boolean transferred, byte[] cookie) {
            if (!xuid.isEmpty() || incomingXuid != null) {
                return id.equals(incomingId) && xuid.equals(incomingXuid);
            }
            return transferred && (!onlineMode || id.equals(incomingId)) && cookie != null
                    && MessageDigest.isEqual(Base64.getDecoder().decode(secret), cookie);
        }
    }

    Properties encode() {
        Properties result = new Properties();
        result.setProperty("backend", backend.toString());
        result.setProperty("game", game);
        result.setProperty("expires", Long.toString(expires));
        result.setProperty("count", Integer.toString(members.size()));
        for (int i = 0; i < members.size(); i++) {
            Member member = members.get(i);
            String prefix = "member." + i + ".";
            result.setProperty(prefix + "id", member.id.toString());
            result.setProperty(prefix + "name", member.name);
            result.setProperty(prefix + "xuid", member.xuid);
            result.setProperty(prefix + "secret", member.secret);
        }
        return result;
    }

    static MatchRoster decode(Properties data) {
        int count = Integer.parseInt(data.getProperty("count"));
        if (count < 2 || count > 8) throw new IllegalArgumentException("Invalid roster size");
        var members = new java.util.ArrayList<Member>(count);
        for (int i = 0; i < count; i++) {
            String prefix = "member." + i + ".";
            members.add(new Member(UUID.fromString(data.getProperty(prefix + "id")), data.getProperty(prefix + "name"),
                    data.getProperty(prefix + "xuid"), data.getProperty(prefix + "secret")));
        }
        return new MatchRoster(UUID.fromString(data.getProperty("backend")), data.getProperty("game"),
                Long.parseLong(data.getProperty("expires")), members);
    }
}
