package org.thehill.hill175.moderation;

import java.lang.Character.UnicodeScript;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class ProfanityMatcher {
    static final int MAX_RULE_LENGTH = 256;
    private static final int MAX_MATCH_SPAN = 256;
    private static final int MAX_RULES = 65536;
    private static final long MAX_RULE_CHARACTERS = 2L * 1024 * 1024;
    private static final int MODES = 4;
    private static final int MAX_WILDCARDS = 3;
    private static final int WILDCARD_BUDGET = 200_000;
    private static final char WILDCARD = '';
    private static final int MIN_STRICT_PIECE = 4;
    private static final int MIN_ENGLISH_PIECE = 3;
    private static final Set<UnicodeScript> UNSPACED_SCRIPTS = EnumSet.of(UnicodeScript.HAN, UnicodeScript.HIRAGANA,
            UnicodeScript.KATAKANA, UnicodeScript.THAI, UnicodeScript.LAO, UnicodeScript.KHMER,
            UnicodeScript.MYANMAR, UnicodeScript.TIBETAN, UnicodeScript.YI);
    private static final Set<UnicodeScript> OPTIONAL_MARK_SCRIPTS = EnumSet.of(UnicodeScript.LATIN,
            UnicodeScript.GREEK, UnicodeScript.CYRILLIC, UnicodeScript.ARABIC, UnicodeScript.HEBREW,
            UnicodeScript.COMMON, UnicodeScript.INHERITED);

    /** Where a rule may match, and whether its letters may be spaced apart. */
    enum Anchor {
        /** A whole English word; one-letter pieces may be spaced apart ("f u c k", never "pen is" or "por no"). */
        WORD(true, Spacing.SINGLE, true, true, true, false),
        /** A whole word whose letters may be split by spaces anywhere ("fu ck"); kept for a few strong roots. */
        SPACED_WORD(true, Spacing.ANY, true, true, true, false),
        /** A whole word in another language; only one-letter pieces may be spaced ("p u t a", never "put a"). */
        STRICT_WORD(true, Spacing.SINGLE, true, true, false, false),
        /** The start of a word, followed by anything ("shitstorm"). */
        PREFIX(true, Spacing.NONE, false, false, true, true),
        /** Anywhere inside a word ("xxfuckxx"). */
        INFIX(false, Spacing.NONE, false, false, true, true),
        /** Scripts written without spaces (Chinese, Japanese, Thai): anywhere, spaces ignored. */
        UNSPACED(false, Spacing.ANY, false, true, false, true),
        /** Korean: the start of a word, so attached particles still match; one-syllable pieces may be spaced. */
        SYLLABIC(true, Spacing.SINGLE, false, true, false, true);

        private final boolean requireStart;
        private final Spacing spacing;
        private final boolean requireEnd;
        /** Exact letter runs: a letter must repeat three or more times to read as stretched ('book' is not 'bok'). */
        private final boolean exactRuns;
        /** English evasion spellings apply (v for u, "1" for l); other languages keep their own letters. */
        private final boolean folded;
        /**
         * Whether a rule written without diacritics still matches a word typed with them. Whole-word rules do not, so
         * Romanian "după" is not Polish "dupa" and Vietnamese "thốt" is not "thot". Strong roots do ("fück").
         */
        private final boolean accentBlind;

        Anchor(boolean requireStart, Spacing spacing, boolean requireEnd, boolean exactRuns, boolean folded,
               boolean accentBlind) {
            this.requireStart = requireStart;
            this.spacing = spacing;
            this.requireEnd = requireEnd;
            this.exactRuns = exactRuns;
            this.folded = folded;
            this.accentBlind = accentBlind;
        }
    }

    private enum Spacing { NONE, SINGLE, ANY }

    record Rule(String text, Anchor anchor) {
        /**
         * Parses "*term*" as {@link Anchor#INFIX}, "term*" as {@link Anchor#PREFIX}, "~term" as
         * {@link Anchor#SPACED_WORD} and anything else as {@code plain}.
         */
        static Rule parse(String spec, Anchor plain) {
            if (spec == null) {
                throw new IllegalArgumentException("Moderation rules must contain text.");
            }
            String trimmed = spec.strip();
            if (trimmed.length() > 1 && trimmed.startsWith("~")) {
                return new Rule(trimmed.substring(1), Anchor.SPACED_WORD);
            }
            if (trimmed.length() > 2 && trimmed.startsWith("*") && trimmed.endsWith("*")) {
                return new Rule(trimmed.substring(1, trimmed.length() - 1), Anchor.INFIX);
            }
            if (trimmed.length() > 1 && trimmed.endsWith("*")) {
                return new Rule(trimmed.substring(0, trimmed.length() - 1), Anchor.PREFIX);
            }
            return new Rule(trimmed, plain);
        }
    }

    private final List<Map<Anchor, Node>> blocked;
    private final List<Map<Anchor, Node>> allowed;
    private final int maxTextLength;

    ProfanityMatcher(Collection<Rule> blockedRules, Collection<Rule> allowedRules, int maxTextLength) {
        if (blockedRules.size() > MAX_RULES || allowedRules.size() > MAX_RULES) {
            throw new IllegalArgumentException("Too many moderation rules.");
        }
        long characters = 0;
        for (Rule rule : blockedRules) {
            characters += rule == null || rule.text() == null ? 0 : rule.text().length();
        }
        for (Rule rule : allowedRules) {
            characters += rule == null || rule.text() == null ? 0 : rule.text().length();
        }
        if (characters > MAX_RULE_CHARACTERS) {
            throw new IllegalArgumentException("Moderation rules exceed the local memory budget.");
        }
        this.maxTextLength = maxTextLength;
        List<Map<Anchor, Node>> blockedModes = new ArrayList<>();
        List<Map<Anchor, Node>> allowedModes = new ArrayList<>();
        for (int mode = 0; mode < MODES; mode++) {
            blockedModes.add(build(blockedRules, mode));
            allowedModes.add(build(allowedRules, mode));
        }
        blocked = List.copyOf(blockedModes);
        allowed = List.copyOf(allowedModes);
    }

    boolean allows(String text) {
        if (text == null || text.isEmpty()) {
            return true;
        }
        if (text.length() > maxTextLength) {
            return false;
        }
        int[] budget = {WILDCARD_BUDGET};
        boolean ascii = text.chars().allMatch(point -> point < 0x80);
        try {
            for (int mode = 0; mode < MODES; mode++) {
                String normalized = normalize(text, mode, false);
                if (normalized.length() > maxTextLength) {
                    return false;
                }
                if (normalized.isEmpty()) {
                    continue;
                }
                int[] accented = ascii ? null : accentedTokens(normalized, normalize(text, mode, true));
                int[] allowedUntil = new int[normalized.length()];
                for (Map.Entry<Anchor, Node> trie : allowed.get(mode).entrySet()) {
                    scan(normalized, null, trie.getValue(), trie.getKey(), budget, (start, end) -> {
                        allowedUntil[start] = Math.max(allowedUntil[start], end);
                        return false;
                    });
                }
                for (int index = 1; index < allowedUntil.length; index++) {
                    allowedUntil[index] = Math.max(allowedUntil[index], allowedUntil[index - 1]);
                }
                Map<Anchor, Node> rules = blocked.get(mode);
                for (Map.Entry<Anchor, Node> trie : rules.entrySet()) {
                    if (scan(normalized, accented, trie.getValue(), trie.getKey(), budget,
                            (start, end) -> allowedUntil[start] < end)) {
                        return false;
                    }
                }
                if (hasBlockedCompound(normalized, accented, rules, allowedUntil, budget)) {
                    return false;
                }
            }
        } catch (BudgetExceeded exception) {
            return false;
        }
        return true;
    }

    private static Map<Anchor, Node> build(Collection<Rule> rules, int mode) {
        Map<Anchor, Node> tries = new EnumMap<>(Anchor.class);
        for (Rule rule : rules) {
            if (rule == null || rule.anchor() == null) {
                throw new IllegalArgumentException("Moderation rules must name their anchor.");
            }
            String normalized = normalizeRule(rule.text(), mode);
            Anchor anchor = anchorFor(normalized, rule.anchor());
            if (mode > 0 && !foldsInMode(normalizeRule(rule.text(), 0), anchor, mode)) {
                continue;
            }
            boolean plain = normalize(rule.text(), 0, false).equals(normalize(rule.text(), 0, true));
            add(tries.computeIfAbsent(anchor, ignored -> new Node()), normalized, plain);
        }
        return tries;
    }

    /**
     * Whether a rule joins the trie of a spelling mode. The text side is folded in every mode, so a rule that the
     * fold would change matches words it never named: mode 2 would read "perv" as "peru" and Swedish "javla" as
     * Spanish "jaula", and mode 3 would turn the digit in "鸡8" into a space and leave a bare "鸡". Mode 0 already
     * matches those rules as written.
     */
    private static boolean foldsInMode(String literal, Anchor anchor, int mode) {
        return switch (mode) {
            case 2 -> anchor.folded && literal.indexOf('v') < 0;
            case 3 -> literal.chars().noneMatch(point -> point >= '0' && point <= '9');
            default -> true;
        };
    }

    private static Anchor anchorFor(String normalized, Anchor requested) {
        boolean syllabic = false;
        for (int offset = 0; offset < normalized.length();) {
            int point = normalized.codePointAt(offset);
            offset += Character.charCount(point);
            UnicodeScript script = UnicodeScript.of(point);
            if (UNSPACED_SCRIPTS.contains(script)) {
                return Anchor.UNSPACED;
            }
            syllabic |= script == UnicodeScript.HANGUL;
        }
        if (syllabic && (requested == Anchor.WORD || requested == Anchor.STRICT_WORD)) {
            return Anchor.SYLLABIC;
        }
        return requested;
    }

    private static String normalizeRule(String term, int mode) {
        if (term == null || term.isBlank() || term.length() > MAX_RULE_LENGTH) {
            throw new IllegalArgumentException("Moderation rules must contain 1 to 256 characters.");
        }
        String normalized = normalize(term, mode).replace(WILDCARD, ' ').strip();
        if (normalized.isBlank() || normalized.length() > MAX_RULE_LENGTH) {
            throw new IllegalArgumentException("Moderation rule has no usable text or is too long.");
        }
        return normalized;
    }

    private static void add(Node root, String term, boolean plain) {
        Node node = root;
        List<Integer> counts = new ArrayList<>();
        char previous = 0;
        for (int index = 0; index < term.length(); index++) {
            char current = term.charAt(index);
            if (current == previous) {
                int last = counts.size() - 1;
                counts.set(last, counts.get(last) + 1);
            } else {
                node = node.childOrAdd(current);
                counts.add(1);
                previous = current;
            }
        }
        int[] runs = counts.stream().mapToInt(Integer::intValue).toArray();
        node.addRuns(runs, plain);
    }

    private static boolean scan(String text, int[] accented, Node root, Anchor anchor, int[] budget, Match match) {
        if (root.keys.length == 0) {
            return false;
        }
        Walk walk = new Walk(text, anchor.spacing, anchor.requireEnd, anchor.exactRuns, anchor != Anchor.STRICT_WORD,
                anchor.accentBlind ? null : accented, budget, match);
        for (int start = 0; start < text.length(); start++) {
            if (!wordAt(text, start)
                    || (anchor.requireStart && start > 0 && isWordChar(text.codePointBefore(start)))) {
                continue;
            }
            walk.start = start;
            walk.limit = Math.min(text.length(), start + MAX_MATCH_SPAN);
            if (walk.from(start, root, (char) 0, -1, 0, 0, 0, false)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasBlockedCompound(String text, int[] accented, Map<Anchor, Node> rules, int[] allowedUntil,
                                              int[] budget) {
        Node word = rules.get(Anchor.WORD);
        Node strict = rules.get(Anchor.STRICT_WORD);
        Node spaced = rules.get(Anchor.SPACED_WORD);
        if (word == null && strict == null && spaced == null) {
            return false;
        }
        boolean[] reachable = new boolean[MAX_MATCH_SPAN + 1];
        for (int start = 0; start < text.length();) {
            int separator = text.indexOf(' ', start);
            int end = separator < 0 ? text.length() : separator;
            int length = end - start;
            if (length > 1 && length <= MAX_MATCH_SPAN && allowedUntil[start] < end
                    && isBlockedCompound(text, accented, word, spaced, strict, start, end, reachable, budget)) {
                return true;
            }
            start = end + 1;
        }
        return false;
    }

    private static boolean isBlockedCompound(String text, int[] accented, Node word, Node spaced, Node strict, int start,
                                             int end, boolean[] reachable, int[] budget) {
        Arrays.fill(reachable, 0, end - start + 1, false);
        reachable[0] = true;
        Match piece = (pieceStart, pieceEnd) -> {
            if (pieceEnd == end) {
                return pieceStart > start;
            }
            reachable[pieceEnd - start] = true;
            return false;
        };
        Match englishPiece = (pieceStart, pieceEnd) -> pieceEnd - pieceStart >= MIN_ENGLISH_PIECE
                && piece.found(pieceStart, pieceEnd);
        Match longPiece = (pieceStart, pieceEnd) -> pieceEnd - pieceStart >= MIN_STRICT_PIECE
                && piece.found(pieceStart, pieceEnd);
        Walk english = new Walk(text, Spacing.NONE, false, true, true, accented, budget, englishPiece);
        Walk other = new Walk(text, Spacing.NONE, false, true, false, accented, budget, longPiece);
        english.limit = end;
        other.limit = end;
        for (int position = start; position < end; position++) {
            if (!reachable[position - start]) {
                continue;
            }
            english.start = position;
            other.start = position;
            if ((word != null && english.from(position, word, (char) 0, -1, 0, 0, 0, false))
                    || (spaced != null && english.from(position, spaced, (char) 0, -1, 0, 0, 0, false))
                    || (strict != null && other.from(position, strict, (char) 0, -1, 0, 0, 0, false))) {
                return true;
            }
        }
        return false;
    }

    /**
     * One candidate walk through a rule trie. Repeated letters may stretch a rule's letter runs, and a space in a
     * rule is a trie edge: text must have a space there, unless {@code joinedPhrases} also accepts "blowjob" for
     * "blow job". Other languages need the space, so Romanian "ma ta" never matches Spanish "mata".
     */
    private static final class Walk {
        private final String text;
        private final Spacing spacing;
        private final boolean requireEnd;
        private final boolean exactRuns;
        private final boolean joinedPhrases;
        /** Running count of characters in accented words, or null when diacritics do not matter. */
        private final int[] accented;
        private final int[] budget;
        private final Match match;
        private final int[] counts = new int[MAX_RULE_LENGTH + 1];
        private int start;
        private int limit;

        private Walk(String text, Spacing spacing, boolean requireEnd, boolean exactRuns, boolean joinedPhrases,
                     int[] accented, int[] budget, Match match) {
            this.text = text;
            this.spacing = spacing;
            this.requireEnd = requireEnd;
            this.exactRuns = exactRuns;
            this.joinedPhrases = joinedPhrases;
            this.accented = accented;
            this.budget = budget;
            this.match = match;
        }

        private boolean from(int position, Node node, char previous, int run, int wild, int real, int chunk,
                             boolean crossed) {
            for (; position < limit; position++) {
                char current = text.charAt(position);
                if (current == ' ') {
                    Node phrase = previous == ' ' ? null : node.child(' ');
                    if (phrase != null) {
                        counts[run + 1] = 1;
                        if (from(position + 1, phrase, ' ', run + 1, wild, real, 0, crossed)) {
                            return true;
                        }
                    }
                    if (spacing == Spacing.NONE || (spacing == Spacing.SINGLE && chunk != 1)) {
                        return false;
                    }
                    crossed = true;
                    chunk = 0;
                    continue;
                }
                if (current == WILDCARD) {
                    return wildcard(position, node, previous, run, wild, real, chunk + 1, crossed);
                }
                chunk++;
                real++;
                if (joinedPhrases && run >= 0 && previous != ' ') {
                    Node phrase = node.child(' ');
                    Node joined = phrase == null ? null : phrase.child(current);
                    if (joined != null) {
                        counts[run + 1] = 1;
                        counts[run + 2] = 1;
                        if (accepts(position + 1, joined, run + 2, wild, real, chunk, crossed)
                                || from(position + 1, joined, current, run + 2, wild, real, chunk, crossed)) {
                            return true;
                        }
                    }
                }
                if (current == previous) {
                    counts[run]++;
                } else {
                    node = node.child(current);
                    if (node == null) {
                        return false;
                    }
                    previous = current;
                    counts[++run] = 1;
                }
                if (accepts(position + 1, node, run, wild, real, chunk, crossed)) {
                    return true;
                }
            }
            return false;
        }

        private boolean wildcard(int position, Node node, char previous, int run, int wild, int real, int chunk,
                                 boolean crossed) {
            if (wild == MAX_WILDCARDS || run + 1 >= counts.length) {
                return false;
            }
            int next = position + 1;
            int saved = run >= 0 ? counts[run] : 0;
            if (run >= 0) {
                spend();
                counts[run] = saved + 1;
                boolean found = accepts(next, node, run, wild + 1, real, chunk, crossed)
                        || from(next, node, previous, run, wild + 1, real, chunk, crossed);
                counts[run] = saved;
                if (found) {
                    return true;
                }
            }
            for (int index = 0; index < node.keys.length; index++) {
                if (node.keys[index] == ' ') {
                    continue;
                }
                spend();
                counts[run + 1] = 1;
                Node child = node.nodes[index];
                boolean found = accepts(next, child, run + 1, wild + 1, real, chunk, crossed)
                        || from(next, child, node.keys[index], run + 1, wild + 1, real, chunk, crossed);
                if (run >= 0) {
                    counts[run] = saved;
                }
                if (found) {
                    return true;
                }
            }
            return false;
        }

        private boolean accepts(int end, Node node, int run, int wild, int real, int chunk, boolean crossed) {
            if (node.runs.length == 0 || (requireEnd && wordAt(text, end))
                    || (wild > 0 && (real < 2 || real < wild))
                    || (crossed && spacing == Spacing.SINGLE && chunk != 1)) {
                return false;
            }
            boolean accentedSpan = accented != null && accented[end] > accented[start];
            for (int entry = 0; entry < node.runs.length; entry++) {
                int[] required = node.runs[entry];
                if (required.length != run + 1 || (accentedSpan && node.plain[entry])) {
                    continue;
                }
                boolean enough = true;
                for (int index = 0; enough && index < required.length; index++) {
                    int seen = counts[index];
                    enough = exactRuns ? seen == required[index] || (seen > required[index] && seen >= 3)
                            : seen >= required[index];
                }
                if (enough) {
                    return match.found(start, end);
                }
            }
            return false;
        }

        private void spend() {
            if (--budget[0] < 0) {
                throw new BudgetExceeded();
            }
        }
    }

    private static boolean wordAt(String text, int position) {
        return position < text.length() && isWordChar(text.codePointAt(position));
    }

    private static boolean isWordChar(int point) {
        return point == WILDCARD || Character.isLetterOrDigit(point) || isMark(point);
    }

    private static boolean isMark(int point) {
        int type = Character.getType(point);
        return type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }

    /**
     * Folds text for matching. Mode 0 is literal, modes 1 and 2 read leetspeak two ways (mode 2 also reads
     * v as u), and mode 3 treats digits as spaces. Diacritics are dropped for scripts where they
     * are optional, and kept where they change the letter (Thai, Devanagari, kana voicing, Hangul).
     */
    static String normalize(String text, int mode) {
        return normalize(text, mode, false);
    }

    /**
     * Finds the words typed with diacritics: {@code marked} is the same text folded with them kept, so its words line
     * up one to one with {@code normalized}. Returns a running count of characters in accented words, or null.
     */
    private static int[] accentedTokens(String normalized, String marked) {
        if (normalized.equals(marked)) {
            return null;
        }
        String[] plainWords = normalized.split(" ", -1);
        String[] markedWords = marked.split(" ", -1);
        if (plainWords.length != markedWords.length) {
            return null;
        }
        int[] accented = new int[normalized.length() + 1];
        int position = 0;
        for (int word = 0; word < plainWords.length; word++) {
            boolean differs = !plainWords[word].equals(markedWords[word]);
            for (int index = 0; index < plainWords[word].length(); index++, position++) {
                accented[position + 1] = accented[position] + (differs ? 1 : 0);
            }
            if (position < normalized.length()) {
                accented[position + 1] = accented[position];
                position++;
            }
        }
        return accented;
    }

    private static String normalize(String text, int mode, boolean keepAccents) {
        String decomposed = Normalizer.normalize(text, Normalizer.Form.NFKD).toLowerCase(Locale.ROOT);
        StringBuilder result = new StringBuilder(decomposed.length());
        boolean[] lettered = mode == 1 || mode == 2 ? letteredTokens(decomposed) : null;
        boolean keepMarks = false;
        for (int offset = 0; offset < decomposed.length();) {
            int point = decomposed.codePointAt(offset);
            offset += Character.charCount(point);
            if (point == '§' && offset < decomposed.length()
                    && "0123456789abcdefklmnorx".indexOf(decomposed.charAt(offset)) >= 0) {
                offset++;
                continue;
            }
            int type = Character.getType(point);
            if (type == Character.FORMAT) {
                continue;
            }
            if (isMark(point)) {
                if ((keepMarks || keepAccents) && !result.isEmpty() && result.charAt(result.length() - 1) != ' ') {
                    result.appendCodePoint(point);
                }
                continue;
            }
            if (isMask(point) && masksLetter(decomposed, offset, result)) {
                result.append(WILDCARD);
                continue;
            }
            if (mode == 3 && point >= '0' && point <= '9') {
                point = ' ';
            } else if (lettered != null && lettered[offset - 1]
                    && ("!|+".indexOf(point) < 0 || insideWord(decomposed, offset, result))) {
                point = switch (point) {
                    case '0' -> 'o';
                    case '1', '!', '|' -> mode == 1 ? 'i' : 'l';
                    case '2' -> 'z';
                    case '3' -> 'e';
                    case '4', '@' -> 'a';
                    case '5', '$' -> 's';
                    case '6', '9' -> 'g';
                    case '7', '+' -> 't';
                    case '8' -> 'b';
                    case 'v' -> mode == 2 ? 'u' : 'v';
                    default -> point;
                };
            }
            point = lookalike(point);
            if (point == 'ß' && !keepAccents) {
                result.append("ss");
                keepMarks = false;
            } else if (Character.isLetterOrDigit(point)) {
                result.appendCodePoint(point);
                keepMarks = !OPTIONAL_MARK_SCRIPTS.contains(UnicodeScript.of(point));
            } else {
                keepMarks = false;
                if (!result.isEmpty() && result.charAt(result.length() - 1) != ' ') {
                    result.append(' ');
                }
            }
        }
        return Normalizer.normalize(result.toString().strip(), Normalizer.Form.NFC);
    }

    /**
     * Marks the characters of each token that holds a real letter. Leetspeak reads digits and symbols as letters
     * only there ("5h1t"), so numbers such as "132" or "$420" stay numbers.
     */
    private static boolean[] letteredTokens(String text) {
        boolean[] lettered = new boolean[text.length()];
        int start = 0;
        boolean letter = false;
        for (int index = 0; index <= text.length(); index++) {
            char current = index < text.length() ? text.charAt(index) : ' ';
            if (Character.isLetterOrDigit(current) || Character.isSurrogate(current) || isMark(current)
                    || "@$!|+".indexOf(current) >= 0 || isMask(current)) {
                letter |= Character.isLetter(current) || Character.isSurrogate(current);
                continue;
            }
            if (letter) {
                Arrays.fill(lettered, start, index, true);
            }
            start = index + 1;
            letter = false;
        }
        return lettered;
    }

    /** '!', '|' and '+' read as letters only between letters ("sh!t"), never as punctuation ("Anna!"). */
    private static boolean insideWord(String text, int offset, StringBuilder result) {
        return !result.isEmpty() && isWordChar(result.codePointBefore(result.length())) && offset < text.length()
                && (Character.isLetterOrDigit(text.codePointAt(offset)) || "!|+".indexOf(text.charAt(offset)) >= 0);
    }

    private static boolean isMask(int point) {
        return point == '*' || point == '#' || point == '∗';
    }

    /** A run of '*' or '#' stands for hidden letters only between letters, as in "f*ck" or "sh#t". */
    private static boolean masksLetter(String text, int offset, StringBuilder result) {
        if (result.isEmpty() || !isWordChar(result.codePointBefore(result.length()))) {
            return false;
        }
        int next = offset;
        while (next < text.length() && isMask(text.charAt(next))) {
            next++;
        }
        if (next >= text.length()) {
            return false;
        }
        int point = text.codePointAt(next);
        return Character.isLetterOrDigit(point) || "@$!|+".indexOf(point) >= 0;
    }

    private static int lookalike(int point) {
        return switch (point) {
            case 'а', 'α', 'ᴀ', 'ɑ' -> 'a';
            case 'в', 'ʙ' -> 'b';
            case 'с', 'ϲ', 'ᴄ' -> 'c';
            case 'ᴅ', 'đ', 'ð' -> 'd';
            case 'е', 'ε', 'ᴇ' -> 'e';
            case 'ꜰ' -> 'f';
            case 'ɢ', 'ɡ' -> 'g';
            case 'һ', 'н', 'ʜ' -> 'h';
            case 'і', 'ι', 'ɪ', 'ı', 'ɩ' -> 'i';
            case 'ј', 'ᴊ' -> 'j';
            case 'к', 'κ', 'ᴋ' -> 'k';
            case 'ӏ', 'ʟ', 'ł' -> 'l';
            case 'м', 'μ', 'ᴍ' -> 'm';
            case 'η', 'ɴ' -> 'n';
            case 'о', 'ο', 'ø', 'ᴏ' -> 'o';
            case 'р', 'ρ', 'ᴘ' -> 'p';
            case 'ʀ' -> 'r';
            case 'ѕ', 'ꜱ' -> 's';
            case 'т', 'τ', 'ᴛ' -> 't';
            case 'ᴜ' -> 'u';
            case 'ν', 'ᴠ' -> 'v';
            case 'ᴡ' -> 'w';
            case 'х', 'χ' -> 'x';
            case 'у', 'υ', 'ʏ' -> 'y';
            case 'ᴢ' -> 'z';
            case '∗' -> '*';
            default -> point;
        };
    }

    /** A trie node with children in sorted arrays; thousands of rules stay small in memory. */
    private static final class Node {
        private static final char[] NO_KEYS = {};
        private static final Node[] NO_NODES = {};
        private static final int[][] NO_RUNS = {};
        private char[] keys = NO_KEYS;
        private Node[] nodes = NO_NODES;
        /** Minimum letter runs of each rule ending here. */
        private int[][] runs = NO_RUNS;
        /** Whether each of those rules was written without diacritics. */
        private boolean[] plain = {};

        private Node child(char key) {
            int index = Arrays.binarySearch(keys, key);
            return index < 0 ? null : nodes[index];
        }

        private Node childOrAdd(char key) {
            int index = Arrays.binarySearch(keys, key);
            if (index >= 0) {
                return nodes[index];
            }
            int at = -index - 1;
            char[] grownKeys = new char[keys.length + 1];
            Node[] grownNodes = new Node[nodes.length + 1];
            System.arraycopy(keys, 0, grownKeys, 0, at);
            System.arraycopy(nodes, 0, grownNodes, 0, at);
            System.arraycopy(keys, at, grownKeys, at + 1, keys.length - at);
            System.arraycopy(nodes, at, grownNodes, at + 1, nodes.length - at);
            Node created = new Node();
            grownKeys[at] = key;
            grownNodes[at] = created;
            keys = grownKeys;
            nodes = grownNodes;
            return created;
        }

        private void addRuns(int[] required, boolean plainRule) {
            for (int entry = 0; entry < runs.length; entry++) {
                if (Arrays.equals(runs[entry], required)) {
                    plain[entry] &= plainRule;
                    return;
                }
            }
            runs = Arrays.copyOf(runs, runs.length + 1);
            runs[runs.length - 1] = required;
            plain = Arrays.copyOf(plain, plain.length + 1);
            plain[plain.length - 1] = plainRule;
        }
    }

    private static final class BudgetExceeded extends RuntimeException {
        private BudgetExceeded() {
            super(null, null, false, false);
        }
    }

    @FunctionalInterface
    private interface Match {
        boolean found(int start, int end);
    }
}
