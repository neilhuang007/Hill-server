# Imported moderation vocabulary

Hill's chat check combines three established open vocabularies with a small,
reviewed school policy layer. Every source is bundled, pinned by SHA-256 and
read as data. Nothing is downloaded at runtime, and a missing or changed source
fails closed while moderation is enabled.

## English: cuss

- Project: **cuss**, by Titus Wormer and contributors, `words/cuss`.
- Version: **2.2.0**.
- Git commit: **6bab3fef250481e34ba55bc400fac5c6d25f1429**.
- Repository: <https://github.com/words/cuss>.
- Source: <https://github.com/words/cuss/blob/6bab3fef250481e34ba55bc400fac5c6d25f1429/index.js>.
- License: **MIT**, copyright (c) 2016 Titus Wormer
  <tituswormer@gmail.com>. The full required notice is preserved alongside this
  file in `cuss-LICENSE.txt` and included in the plugin JAR.
- Upstream license:
  <https://github.com/words/cuss/blob/6bab3fef250481e34ba55bc400fac5c6d25f1429/license>.
- Upstream explanation, data attribution and caveats:
  <https://github.com/words/cuss/blob/6bab3fef250481e34ba55bc400fac5c6d25f1429/readme.md>.

`cuss-en.js` is the upstream English `index.js`, copied without vocabulary or
rating changes. It is parsed as data by Java; JavaScript is never executed and
Node.js is not a runtime dependency.

The pinned file contains **1,795 entries**: 1,255 rated 2, 285 rated 1 and 255
rated 0. These are measured from this exact source, rather than the approximate
counts in the upstream README. Ratings describe certainty of profane use, not
severity. Upstream credits Luis von Ahn's Research Group at Carnegie Mellon,
Wikipedia's list of ethnic slurs, and later contributors as English data sources.

The upstream author explicitly warns against treating this research vocabulary
as a reliable profanity filter. Hill uses it only as a bounded local lexical
check, not a semantic classifier, an endorsement of its labels, or a guarantee of
school safety. It can reject legitimate discussion and miss harmful language.
See `docs/operations/chat-safety.md` in the source repository for actual coverage
and operational limits.

### School policy supplement

`school-additions.txt` contains **88 entries selected verbatim from the same
pinned upstream vocabulary**, all rated 1. This promotes common swearing and
explicit sexual/genital terminology into the default school check without
blocking every ambiguous rating-1 word. It is a policy selection from an
established vocabulary, not a replacement tiny handwritten wordlist. The same
MIT attribution applies. These entries are school policy: the exclusion list
below never removes them, from cuss or from any other source.

## Multilingual: ModernMT profanity-filter

- Project: **profanity-filter**, by ModernMT, `modernmt/profanity-filter`.
- Version: **1.0.1**, Maven Central `com.modernmt.text:profanity-filter:1.0.1`,
  built from tag `v1.0.1`, commit **217979859fc2ed11cb1561bb217ed63783bb25ad**.
- Repository: <https://github.com/modernmt/profanity-filter>.
- License: **Apache License 2.0**. The license text is preserved in
  `modernmt-LICENSE.txt` and included in the plugin JAR.
- JAR SHA-256: `20ec8bae65f81e72a36a73bb623e395bf43e8db2ad1276a08a94a9693fd0af23`.
  The artifact has no transitive dependencies.

The library is a Gradle dependency, so its own `dictionary.<language>` resources
ship inside the plugin JAR unchanged. Hill reads them with the library's
`Dictionary.read` parser and matches them with its own matcher, since the
library's matcher has no word anchoring or evasion handling. Entries carry a
score, and Hill keeps those at or above the library's own default threshold of
0.3 (unscored entries outside English are kept as well).

The 51 dictionaries hold **7,919 entries**. Thai (`th`) and Hindi (`hi`) are
read for the digest but not used, because those files store every vowel sign as
a space (`मादरचोद` appears as `म दरच द`), so they could never match real text.
After the exclusions and short-term rules below, **4,583 entries in 49 languages**
are active. The combined digest covers each language code and the exact bytes
of all 51 dictionaries.

## Multilingual: LDNOOBW

- Project: **List of Dirty, Naughty, Obscene, and Otherwise Bad Words**,
  `LDNOOBW/List-of-Dirty-Naughty-Obscene-and-Otherwise-Bad-Words`.
- Git commit: **5faf2ba42d7b1c0977169ec3611df25a3c08eb13**.
- Repository: <https://github.com/LDNOOBW/List-of-Dirty-Naughty-Obscene-and-Otherwise-Bad-Words>.
- License: **Creative Commons Attribution 4.0 International** (CC BY 4.0),
  © 2012 to 2020 Shutterstock, Inc. The license text is preserved in
  `ldnoobw-LICENSE.txt` and included in the plugin JAR.

`ldnoobw/<language>.txt` holds the upstream files for 26 languages, copied
byte for byte with a `.txt` suffix added: ar, cs, da, de, eo, es, fa, fi, fil,
fr, fr-CA-u-sd-caqc, hi, hu, it, ja, kab, ko, nl, no, pl, pt, ru, sv, th, tr and
zh. English is left out because cuss covers it, and Klingon is left out. Hill
selects entries at load time (see below) and does not edit the files. Of
**2,260 entries**, **1,362** are active.

## Hill school policy files

These are Hill's own reviewed lists, not imported data.

| File | Purpose |
| --- | --- |
| `hill-slang-en.txt` | 117 English rules the vocabularies miss: strong roots that match inside other words ("fuckfuckfuck"), spaced forms, chat slang (`stfu`, `kys`) and evasion spellings. |
| `hill-slang-intl.txt` | 206 slang words and phrases in other languages, including romanized forms such as pinyin, Korean `tlqkf` and Vietnamese `vcl`. |
| `hill-clean-words.txt` | 22 allowed words that contain a strong root, such as `Scunthorpe`, `cum laude`, `shiitake`, `kung fu` and `homosexual`. |
| `vocabulary-exclusions.txt` | 2,301 imported terms that are dropped, one per line with the reason. |

The exclusions were reviewed language by language against everyday vocabulary,
frequency lists and books. A term is dropped when it is an ordinary word, name
or neutral term in its own or another common language (Swedish `fick` "got",
Dutch `kunt` "you can", Portuguese `teste` "test", the name `Willie`), a
clinical or identity word, or a mild word such as "damn". Matching is on the
folded form, so one line covers its accented and unaccented spellings.

The loader also drops, without a list, imported entries of two letters or fewer,
single Chinese or Korean characters (except a few that are only ever vulgar),
Thai entries under three characters, and Latin-letter entries in the Chinese,
Japanese, Korean and Thai lists.

## Integrity

SHA-256 values for UTF-8 files with LF line endings:

| File | SHA-256 |
| --- | --- |
| `cuss-en.js` | `1d18ada207c6551513c767492b9441619ceea0dfe0895552410040ee0c937223` |
| `cuss-LICENSE.txt` | `ca4662cb5d1b738fbe5350c0d5485ba11773b4b7208974082ae6e129a52d631d` |
| `school-additions.txt` | `10ddddadf5d4ec32cc9749ffbbc5ba936bdc4ec0dc6a423a4fa07a53acf38acf` |
| `modernmt-LICENSE.txt` | `162b4c35b31e1c1e5718c8fe78322da9a28753d3c11595f005e24141b4d48857` |
| `ldnoobw-LICENSE.txt` | `55bfbc1759943f7d19acfc68e35644b7fbe10cd8d39ab3551ce5ecff5dda9979` |
| `hill-slang-en.txt` | `e3b86a04aa9128b1b954a48c60174c7f25b71948fc2cfb63b54a87da7875bdce` |
| `hill-slang-intl.txt` | `99aa4d6ee9152d6284d57fbf605b69cef1463d366d161a74e9d09f04f7064d81` |
| `hill-clean-words.txt` | `6e5ae9682ed58c950e71048d9febd97e83e2e8299a8d62254eed2eee276e5b4d` |
| `vocabulary-exclusions.txt` | `73877ea30c6e6f4581e332e6b4f2a23a7203e92639801b3e4344c3cb39ca3294` |
| ModernMT dictionaries (combined) | `af1515664bb1fb200b54017c3690b0e896c813fedcc2e24b0758bc9770ebc1c9` |
| `ldnoobw/` (combined) | `b6d2b70e75bbb13acc8778ea59ece5c231b84b1a132943bed1dbdecfc94a0d44` |

The loader verifies every vocabulary and policy hash, plus the cuss structure
and entry counts. It normalizes CRLF to LF before hashing so Windows Git text
conversion does not break the pin. A combined digest hashes each language code,
a zero byte, the file bytes and another zero byte, in the fixed language order
of `SchoolVocabulary`. Upstream updates require deliberate review, new pinned
hashes and updated attribution; the plugin never downloads list updates.
