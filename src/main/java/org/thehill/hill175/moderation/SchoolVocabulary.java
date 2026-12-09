package org.thehill.hill175.moderation;

import com.modernmt.text.profanity.ProfanityFilter;
import com.modernmt.text.profanity.dictionary.Dictionary;
import com.modernmt.text.profanity.dictionary.Profanity;
import org.thehill.hill175.moderation.ProfanityMatcher.Anchor;
import org.thehill.hill175.moderation.ProfanityMatcher.Rule;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.Character.UnicodeScript;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * Every bundled moderation rule: the English cuss vocabulary, the ModernMT multilingual dictionaries
 * (Maven dependency {@code com.modernmt.text:profanity-filter}), the LDNOOBW lists, and Hill's policy files.
 * Each source is pinned by SHA-256 and a changed or missing source fails closed.
 */
final class SchoolVocabulary {
    static final List<String> MODERNMT_LANGUAGES = List.of("ar", "az", "bg", "bs", "ca", "cs", "da", "de", "el",
            "en", "es", "et", "fi", "fr", "ga", "he", "hi", "hr", "hu", "hy", "id", "is", "it", "ja", "ka", "ko",
            "lt", "lv", "mk", "ms", "mt", "nl", "no", "pl", "pt", "ro", "ru", "sk", "sl", "sq", "sr", "sv", "sw",
            "th", "tl", "tr", "uk", "vi", "xh", "zh", "zu");
    static final List<String> LDNOOBW_LANGUAGES = List.of("ar", "cs", "da", "de", "eo", "es", "fa", "fi", "fil",
            "fr", "fr-CA-u-sd-caqc", "hi", "hu", "it", "ja", "kab", "ko", "nl", "no", "pl", "pt", "ru", "sv", "th",
            "tr", "zh");
    /**
     * ModernMT ships its Thai and Hindi dictionaries with every vowel sign replaced by a space ("मादरचोद" is stored
     * as "म दरच द"), so those entries cannot match real text. LDNOOBW covers Thai and romanized Hindi instead.
     */
    private static final Set<String> MODERNMT_UNUSABLE = Set.of("th", "hi");
    /** ModernMT's own default threshold, as used by {@code new ProfanityFilter()}. */
    private static final float MODERNMT_THRESHOLD = 0.3f;
    private static final String MODERNMT_SHA256 = "af1515664bb1fb200b54017c3690b0e896c813fedcc2e24b0758bc9770ebc1c9";
    private static final String LDNOOBW_SHA256 = "b6d2b70e75bbb13acc8778ea59ece5c231b84b1a132943bed1dbdecfc94a0d44";
    private static final String SLANG_EN_SHA256 = "e3b86a04aa9128b1b954a48c60174c7f25b71948fc2cfb63b54a87da7875bdce";
    private static final String SLANG_INTL_SHA256 = "99aa4d6ee9152d6284d57fbf605b69cef1463d366d161a74e9d09f04f7064d81";
    private static final String CLEAN_SHA256 = "6e5ae9682ed58c950e71048d9febd97e83e2e8299a8d62254eed2eee276e5b4d";
    private static final String EXCLUSIONS_SHA256 = "73877ea30c6e6f4581e332e6b4f2a23a7203e92639801b3e4344c3cb39ca3294";
    private static final Set<String> NATIVE_SCRIPT_LISTS = Set.of("ja", "zh", "ko", "th");
    /** Single characters that are vulgar on their own; other one-character Chinese or Korean terms are too common. */
    private static final Set<String> SINGLE_CHARACTER_TERMS = Set.of("肏", "屌", "屄", "𨳒", "閪", "艹", "좆", "썅");

    /** Opens a bundled resource by its path in the plugin JAR, or returns null when it is missing. */
    @FunctionalInterface
    interface Resources {
        InputStream open(String name) throws IOException;
    }

    record Rules(List<Rule> blocked, List<Rule> allowed) {
    }

    private SchoolVocabulary() {
    }

    static Rules load(Resources resources, int minimumRating) throws IOException {
        CussVocabulary.Terms cuss = CussVocabulary.load(resources, minimumRating);
        // The school's additions are its explicit policy, so an exclusion never removes them from any source.
        Set<String> excluded = new HashSet<>(exclusions(resources));
        for (String term : cuss.school()) {
            excluded.remove(ProfanityMatcher.normalize(term, 0));
        }
        List<Rule> blocked = new ArrayList<>();
        for (String term : cuss.rated()) {
            if (!excluded.contains(ProfanityMatcher.normalize(term, 0))) {
                blocked.add(new Rule(term, Anchor.WORD));
            }
        }
        for (String term : cuss.school()) {
            blocked.add(new Rule(term, Anchor.WORD));
        }
        blocked.addAll(policy(resources, "moderation/hill-slang-en.txt", SLANG_EN_SHA256, Anchor.WORD));
        blocked.addAll(policy(resources, "moderation/hill-slang-intl.txt", SLANG_INTL_SHA256, Anchor.STRICT_WORD));
        blocked.addAll(modernMt(excluded));
        blocked.addAll(ldnoobw(resources, excluded));
        List<Rule> allowed = policy(resources, "moderation/hill-clean-words.txt", CLEAN_SHA256, Anchor.WORD);
        return new Rules(List.copyOf(blocked), List.copyOf(allowed));
    }

    private static List<Rule> modernMt(Set<String> excluded) throws IOException {
        MessageDigest digest = sha256();
        List<Rule> rules = new ArrayList<>();
        for (String language : MODERNMT_LANGUAGES) {
            byte[] bytes;
            try (InputStream stream = ProfanityFilter.class.getResourceAsStream("dictionary." + language)) {
                if (stream == null) {
                    throw new IOException("Bundled multilingual moderation vocabulary is missing.");
                }
                bytes = stream.readNBytes(262145);
            }
            if (bytes.length > 262144) {
                throw new IOException("Bundled multilingual moderation vocabulary is too large.");
            }
            update(digest, language, bytes);
            if (MODERNMT_UNUSABLE.contains(language)) {
                continue;
            }
            for (Profanity profanity : Dictionary.read(language, new ByteArrayInputStream(bytes))) {
                float score = profanity.score();
                // A score of 0 means ModernMT never saw the term in its corpus; those are mostly rare slurs.
                boolean scored = score >= MODERNMT_THRESHOLD || (score == 0f && !language.equals("en"));
                if (scored && usable(language, profanity.text(), excluded)) {
                    rules.add(new Rule(profanity.text(), Anchor.STRICT_WORD));
                }
            }
        }
        verify(digest, MODERNMT_SHA256);
        return rules;
    }

    private static List<Rule> ldnoobw(Resources resources, Set<String> excluded) throws IOException {
        MessageDigest digest = sha256();
        List<Rule> rules = new ArrayList<>();
        for (String language : LDNOOBW_LANGUAGES) {
            String text = text(resources, "moderation/ldnoobw/" + language + ".txt");
            update(digest, language, text.getBytes(StandardCharsets.UTF_8));
            for (String line : text.split("\n")) {
                String term = line.strip();
                if (!term.isEmpty() && usable(language, term, excluded)) {
                    rules.add(new Rule(term, Anchor.STRICT_WORD));
                }
            }
        }
        verify(digest, LDNOOBW_SHA256);
        return rules;
    }

    /** Drops imported terms that would block ordinary text in any language. */
    static boolean usable(String language, String term, Set<String> excluded) {
        if (term.isBlank() || term.length() > ProfanityMatcher.MAX_RULE_LENGTH) {
            return false;
        }
        String normalized = ProfanityMatcher.normalize(term, 0);
        String letters = normalized.replace(" ", "");
        if (letters.isEmpty() || excluded.contains(normalized)) {
            return false;
        }
        boolean unspaced = false;
        boolean hangul = false;
        boolean thai = false;
        boolean ascii = true;
        for (int offset = 0; offset < letters.length();) {
            int point = letters.codePointAt(offset);
            offset += Character.charCount(point);
            UnicodeScript script = UnicodeScript.of(point);
            unspaced |= script == UnicodeScript.HAN || script == UnicodeScript.HIRAGANA
                    || script == UnicodeScript.KATAKANA;
            hangul |= script == UnicodeScript.HANGUL;
            thai |= script == UnicodeScript.THAI;
            ascii &= point < 128;
        }
        int characters = letters.codePointCount(0, letters.length());
        if (NATIVE_SCRIPT_LISTS.contains(language) && ascii) {
            return false;
        }
        if ((unspaced || hangul) && characters == 1) {
            return SINGLE_CHARACTER_TERMS.contains(letters);
        }
        if (thai) {
            return characters >= 3;
        }
        return unspaced || hangul || characters > 2;
    }

    private static Set<String> exclusions(Resources resources) throws IOException {
        String text = text(resources, "moderation/vocabulary-exclusions.txt");
        if (!CussVocabulary.digest(text.getBytes(StandardCharsets.UTF_8)).equals(EXCLUSIONS_SHA256)) {
            throw new IOException("Bundled moderation exclusions integrity check failed.");
        }
        Set<String> excluded = new HashSet<>();
        for (String line : text.split("\n")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            int tab = line.indexOf('\t');
            String term = ProfanityMatcher.normalize(tab < 0 ? line : line.substring(0, tab), 0);
            if (term.isEmpty()) {
                throw new IOException("Bundled moderation exclusions are invalid.");
            }
            excluded.add(term);
        }
        return Set.copyOf(excluded);
    }

    private static List<Rule> policy(Resources resources, String name, String sha256, Anchor plain) throws IOException {
        String text = text(resources, name);
        if (!CussVocabulary.digest(text.getBytes(StandardCharsets.UTF_8)).equals(sha256)) {
            throw new IOException("Bundled school moderation policy integrity check failed.");
        }
        List<Rule> rules = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (!line.isBlank() && !line.startsWith("#")) {
                rules.add(Rule.parse(line, plain));
            }
        }
        if (rules.isEmpty()) {
            throw new IOException("Bundled school moderation policy is empty.");
        }
        return rules;
    }

    private static String text(Resources resources, String name) throws IOException {
        return new String(CussVocabulary.resource(resources, name), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static void update(MessageDigest digest, String language, byte[] bytes) {
        digest.update(language.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(bytes);
        digest.update((byte) 0);
    }

    private static void verify(MessageDigest digest, String expected) throws IOException {
        if (!HexFormat.of().formatHex(digest.digest()).equals(expected)) {
            throw new IOException("Bundled multilingual moderation vocabulary integrity check failed.");
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.");
        }
    }
}
