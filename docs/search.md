# Search

Status: implemented (API: [search.proto](../proto/orbits/v1/search.proto)). Referenced from [design.md](design.md) as D13.

`GET /v1/search?query=...` finds messages in the **plain conversations the caller is a member of now**, newest first,
by their current text and attachment names. Filters: `workspace_id`, `conversation_id`, `sender_id`, `after`,
`before` (unix ms). Paging: `cursor` (`next_cursor`). Each hit carries the event as sent plus its current content,
so clients can show edited messages correctly.

## Matching

Every word of the query must match:

| Text | Tokens | Query | Matches |
|---|---|---|---|
| Most scripts (Latin, Cyrillic, ...) | words, lowercased, NFKC; Latin letters without accents, ß → ss; words of 10+ characters also their tails (4+ characters) | each word as a **prefix**, after dropping one common English or German ending; one-letter words are ignored | `depl` → "Deploying" |
| Korean, Chinese, Japanese | every character and every pair of neighbours (bigrams); the katakana long vowel mark `ー` belongs to the word | its bigrams (one character: itself) | `회의` → "내일 회의록을 공유할게요", `의록` too |

Examples by language:

| Language | Query → finds |
|---|---|
| Korean | `회의록` → "회의록을 공유할게요"; `리뷰` → "PR리뷰" |
| English | `deploying` / `deployed` → "deploy", "deploys"; `policies` → "policy"; `running` → "run" |
| German | `Besprechungen` → "Projektbesprechung" (tail of a compound); `strasse` ↔ "Straße"; `fur` ↔ "für"; `Häuser` → "Haus" |
| Japanese | `タワー` → "東京タワーに行きました" (half-width `ﾀﾜｰ` too); `会議 共有` → "明日の会議資料を共有します" |

Bigrams are the classic way to search CJK text without a dictionary. Korean particles stuck to words ("회의록을")
need no special handling, and nothing depends on the database's locale.
The dropped endings (`-ing`, `-ed`, `-ies`, `-es`, `-s`, `-ungen`, `-en`, `-er`, `-ern`, `-em`, `-e`, `-n`, keeping
at least 4 characters) only shorten the prefix a query word must match. So nothing the word itself would find is
lost; results only widen. This is not a real stemmer: irregular forms ("ran" → "run"), German compounds split in the
middle of a short word, and hiragana/katakana spelling variants are not matched.
False positives are possible when every bigram occurs but not next to each other; at message length that is rare.
There is no relevance ranking: results are newest first, like most chat apps.

## How it works

- One row per message in `search_docs` holding its tokens, made in Kotlin (`SearchText`) and stored as text. A GIN
  index on `array_to_tsvector(string_to_array(tokens, ' '))` takes them as lexemes as they are, without Postgres'
  text parser. Queries are `tsquery`s in the same form. Stock PostgreSQL, no extension.
- **Indexing runs in the transaction that writes the event**, so results are never stale and never show deleted
  messages. Edits replace the tokens; deletes and redactions remove the row.
- `conversations.search_seq` records how far each conversation is indexed. Live indexing only applies an event that
  comes right after it. At start, a backfill brings every conversation that is behind up to date in locked batches
  of 500. That covers upgrading an existing server and switching search back on.
- Access is checked at query time against current membership: leaving a conversation removes it from your results.
- **E2EE conversations are never indexed.** The server cannot read them. Clients search their own decrypted
  history.

## Switching it off

`ORBITS_SEARCH=false` stops indexing and the backfill, and the API answers INVALID. Turning it on again catches up from
where each conversation stopped. To drop the index data, truncate `search_docs` and set
`conversations.search_seq = 0`; the next start rebuilds it.

## Cost and limits

- Measured on 200,000 messages: a rare word 0.25 ms, a prefix with 2,200 hits 1.3 ms, **a word in every message
  76 ms**. A query sorts all its matches, so very common words get slower as history grows (seconds at tens of
  millions of messages). If that matters, the next step is to search newest partitions first and stop at a page.
- Writes: one extra row per message and an index update.
- Storage: roughly the text size again for tokens (more for long words, whose tails are indexed), plus the GIN
  index. Changing the token rules rebuilds the index by migration (truncate, reset `search_seq`, backfill on start).
- Large installations that want ranking, typo tolerance or stemming can replace `Search` with an external engine
  behind the same API. The boundary is the class's three entry points (`onAppend`, `forget`, `search`).

## Why in core and not an extension service

D9 first listed search as an extension service. It moved into core (D13) because:

- Results must be limited to the caller's conversations, which needs core's membership. An extension would need a
  token that reads everything, plus a copy of the membership kept in sync.
- An extension builds its index from webhooks/WebSocket, so it lags and can miss events across restarts. Indexing in
  the event's transaction cannot.
- Self-hosting gets search without another service or store. Unlike the push gateway, search serves one server and
  needs no separate credentials, so a separate role buys nothing.
