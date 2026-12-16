-- Tokens changed (accent folding, compound tails, Japanese long vowel mark): rebuild the index on next start.
truncate search_docs;
update conversations set search_seq = 0;
