package org.thehill.hill175.replay;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import java.util.function.Predicate;

record IncidentRecord(long time, UUID actor, String name, Kind kind, UUID world, String worldName,
                      int x, int y, int z, String detail, boolean schoolProfile) {
    static final UUID ENVIRONMENT = new UUID(0, 0);
    enum Kind { BREAK, PLACE, BUCKET_FILL, BUCKET_EMPTY, DAMAGE, DEATH, EXPLOSION, POSITION }

    private static String encode(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String text, boolean schoolLabel) {
        String result;
        try {
            result = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Base64.getUrlDecoder().decode(text))).toString();
        } catch (CharacterCodingException invalid) { throw new IllegalArgumentException("Invalid incident text"); }
        if (schoolLabel ? !ReplayIdentity.validLabel(result) : result.length() > 160 || result.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid incident text");
        }
        return result;
    }

    // V1 is always a transport UUID/handle (or environment), never proof of a school identity.
    // V2 is only emitted for verified school participants and its actor is a replay profile UUID.
    String serialize() {
        return (schoolProfile ? "2\t" : "1\t") + time + "\t" + actor + "\t" + encode(name) + "\t" + kind + "\t" + world + "\t"
                + encode(worldName) + "\t" + x + "\t" + y + "\t" + z + "\t" + encode(detail);
    }

    static IncidentRecord parse(String line) {
        if (line.length() > 2048) throw new IllegalArgumentException("Oversized incident line");
        String[] fields = line.split("\t", -1);
        if (fields.length != 11 || !(fields[0].equals("1") || fields[0].equals("2"))) throw new IllegalArgumentException("Unknown incident format");
        boolean school = fields[0].equals("2");
        return new IncidentRecord(Long.parseLong(fields[1]), UUID.fromString(fields[2]), decode(fields[3], school),
                Kind.valueOf(fields[4]), UUID.fromString(fields[5]), decode(fields[6], false),
                Integer.parseInt(fields[7]), Integer.parseInt(fields[8]), Integer.parseInt(fields[9]), decode(fields[10], false), school);
    }

    static Predicate<IncidentRecord> profile(UUID profileId) {
        return r -> r.schoolProfile && profileId.equals(r.actor);
    }

    static Predicate<IncidentRecord> transport(String nameOrId) {
        if (!nameOrId.matches("[A-Za-z0-9_.-]{1,36}")) throw new IllegalArgumentException("Invalid transport selector");
        return r -> !r.schoolProfile && (r.actor.toString().equalsIgnoreCase(nameOrId) || r.name.equalsIgnoreCase(nameOrId));
    }

    String selector() {
        return schoolProfile ? "profile:" + actor : ENVIRONMENT.equals(actor) ? "source:environment" : "transport:" + actor;
    }
}
