package org.thehill.hill175.minigames.transport;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Async login proofs and the main tick share this one admission window. */
final class Arrivals {
    final MatchRoster roster;
    private final Set<UUID> proved = new HashSet<>();
    private final Set<UUID> joined = new HashSet<>();
    private boolean closed;

    Arrivals(MatchRoster roster) {
        this.roster = roster;
    }

    synchronized MatchRoster.Member candidate(String name, long now) {
        if (closed || now >= roster.expires()) return null;
        return roster.members().stream().filter(m -> m.name().equals(name) && !proved.contains(m.id()))
                .findFirst().orElse(null);
    }

    synchronized boolean prove(MatchRoster.Member member, UUID id, String xuid, boolean online,
                               boolean transferred, byte[] cookie, long now) {
        return !closed && now < roster.expires() && member.accepts(id, xuid, online, transferred, cookie)
                && proved.add(member.id());
    }

    synchronized boolean proved(UUID member) {
        return proved.contains(member);
    }

    synchronized boolean join(UUID id, long now) {
        return !closed && now < roster.expires() && proved.contains(id) && joined.add(id);
    }

    synchronized boolean ready(long now) {
        return !closed && (joined.size() == roster.members().size() || now >= roster.expires());
    }

    synchronized void seal() {
        closed = true;
    }
}
