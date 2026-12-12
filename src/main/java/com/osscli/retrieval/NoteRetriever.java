/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.osscli.retrieval;

import com.osscli.model.PromptContextChunk;
import com.osscli.storage.SqliteStorage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Finds passages in the user's own notes that bear on an arbitrary piece of text.
 *
 * <p>{@link ContextRetriever} answers "what do we know about issue N", which needs an issue to exist and be stored. A
 * pull request under review is neither: it is a title, a set of paths and a diff. This retrieves against that text
 * directly so work already done on the same area is reachable while reviewing, rather than only after the fact.
 *
 * <p>Scores passages rather than whole notes, keeping the best passage per note and deduplicating by content, for the
 * same reasons documented on the issue path: a long note otherwise crowds out every other source, and the corpus holds
 * genuinely duplicated notes saved under several names.
 */
public final class NoteRetriever {

    private static final Logger LOGGER = LogManager.getLogger(NoteRetriever.class);

    private NoteRetriever() {}

    /**
     * Returns the most relevant note passages for {@code queryText}, highest scoring first.
     *
     * <p>Returns empty rather than throwing when the model is absent or the corpus is unindexed. This is an
     * enrichment layer: a review must still be produced for a user who has no notes at all.
     *
     * @param excludePathSubstring notes whose path contains this are skipped; used to keep a review from being handed
     *     its own earlier output about the same change, which would read as corroboration while being an echo
     */
    public static List<PromptContextChunk> retrieveFor(String queryText, int limit, String excludePathSubstring) {
        return retrieveFor(queryText, limit, excludePathSubstring, ContextRetriever.similarityThreshold());
    }

    /**
     * The same, at a floor the caller chooses.
     *
     * <p>Two callers, two questions, and one number cannot answer both. Enriching a review asks
     * "is this note close enough to quote unasked", which wants 0.50 -- a passage that is merely
     * related would be presented as prior work on the same change. A person typing {@code memory
     * search} has asked, and wants what the store has: a paraphrase of a sentence in a real note
     * scores 0.41 against this model, so the stricter floor answers "nothing" to a question the
     * store can answer.
     */
    public static List<PromptContextChunk> retrieveFor(
            String queryText, int limit, String excludePathSubstring, double threshold) {
        if (queryText == null || queryText.isBlank()) {
            return List.of();
        }

        try {
            List<SqliteStorage.ChatChunk> chunks = SqliteStorage.loadPersonalChatChunkVectors();
            if (chunks.isEmpty()) {
                return List.of();
            }

            double[] queryVector = Embeddings.embed(queryText, m -> LOGGER.debug("{}", m));
            if (queryVector == null) {
                return List.of();
            }

            Map<String, SqliteStorage.ChatChunk> bestPerFile = new HashMap<>();
            Map<String, Double> bestScore = new HashMap<>();

            for (SqliteStorage.ChatChunk ch : chunks) {
                if (excludePathSubstring != null && ch.filePath().contains(excludePathSubstring)) {
                    continue;
                }
                double sim = ContextRetriever.similarity(queryVector, ch.vector());
                if (sim < threshold) {
                    continue;
                }
                Double prev = bestScore.get(ch.filePath());
                if (prev == null || sim > prev) {
                    bestScore.put(ch.filePath(), sim);
                    bestPerFile.put(ch.filePath(), ch);
                }
            }

            List<PromptContextChunk> found = new ArrayList<>();
            Set<String> seen = new HashSet<>();

            for (SqliteStorage.ChatChunk ch : bestPerFile.values()) {
                String passage = SqliteStorage.loadPersonalChatChunkContent(ch.filePath(), ch.chunkIndex());
                if (passage == null || passage.isBlank() || !seen.add(passage.strip())) {
                    continue;
                }
                String label = SqliteStorage.loadPersonalChatFileName(ch.filePath());
                found.add(new PromptContextChunk(
                        "chat_memory",
                        (label == null ? ch.filePath() : label) + " (passage " + (ch.chunkIndex() + 1) + ")",
                        passage,
                        bestScore.get(ch.filePath()),
                        ContextRetriever.estimateTokens(passage),
                        true));
            }

            found.sort(Comparator.comparingDouble(PromptContextChunk::relevanceScore)
                    .reversed());
            return found.size() > limit ? found.subList(0, limit) : found;

        } catch (Exception e) {
            LOGGER.debug("Note retrieval unavailable: {}", e.getMessage());
            return List.of();
        }
    }

    /** Why a passage answered a search: its note is named by the number asked for, it mentions it, or it is close in meaning. */
    public enum Match {
        NAMED,
        MENTIONED,
        MEANING
    }

    /** One search answer and the reason it is one. */
    public record Found(PromptContextChunk passage, Match match) {}

    /** A number found in more passages than this distinguishes none of them, and is left to meaning. */
    static final int COMMON_NUMBER = 400;

    /**
     * Answers a typed search: notes named by a number in the query first, then passages that
     * mention it, then everything else by meaning.
     *
     * <p>Meaning alone cannot find a note by its number -- see {@link NamedNumbers} -- and a number
     * is what a maintainer most often has in hand. The three kinds are kept in that order rather
     * than blended into one score, because a note called {@code pr-04270} is the answer to
     * {@code pr 4270} however its passages happen to embed, and a blended score would have to be
     * tuned until it said so.
     *
     * <p>Returns empty when the model is absent or nothing is indexed, so the caller can fall back
     * to term search.
     */
    public static List<Found> search(String queryText, int limit, double threshold) {
        if (queryText == null || queryText.isBlank()) {
            return List.of();
        }
        try {
            List<SqliteStorage.ChatChunk> chunks = SqliteStorage.loadPersonalChatChunkVectors();
            if (chunks.isEmpty()) {
                return List.of();
            }
            double[] queryVector = Embeddings.embed(queryText, m -> LOGGER.debug("{}", m));
            if (queryVector == null) {
                return List.of();
            }

            List<String> numbers = NamedNumbers.in(queryText);
            List<Candidate> ranked =
                    choose(rank(chunks, queryVector, numbers, passagesMentioning(numbers), threshold), numbers, limit);

            List<Found> found = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (Candidate c : ranked) {
                SqliteStorage.ChatChunk ch = c.chunk();
                String passage = SqliteStorage.loadPersonalChatChunkContent(ch.filePath(), ch.chunkIndex());
                if (passage == null || passage.isBlank() || !seen.add(passage.strip())) {
                    continue;
                }
                String label = SqliteStorage.loadPersonalChatFileName(ch.filePath());
                found.add(new Found(
                        new PromptContextChunk(
                                "chat_memory",
                                (label == null ? ch.filePath() : label) + " (passage " + (ch.chunkIndex() + 1) + ")",
                                passage,
                                c.score(),
                                ContextRetriever.estimateTokens(passage),
                                true),
                        c.match()));
            }
            return found;
        } catch (Exception e) {
            LOGGER.debug("Note search unavailable: {}", e.getMessage());
            return List.of();
        }
    }

    /** One note's best passage for a search, before its text has been read. */
    record Candidate(SqliteStorage.ChatChunk chunk, double score, Match match) {}

    /**
     * Orders every note for a search: named, then mentioning, then close enough in meaning.
     *
     * <p>Apart from the storage on purpose, so the order can be tested without a model or a
     * database. A note that is named or mentioned is kept whatever it scores; the floor applies
     * only to notes with nothing but meaning to recommend them.
     *
     * @param mentioning passages holding a number from the query, as {@code path#index}
     */
    static List<Candidate> rank(
            List<SqliteStorage.ChatChunk> chunks,
            double[] queryVector,
            List<String> numbers,
            Set<String> mentioning,
            double threshold) {
        Map<String, SqliteStorage.ChatChunk> best = new HashMap<>();
        Map<String, Double> bestScore = new HashMap<>();
        Map<String, SqliteStorage.ChatChunk> bestMention = new HashMap<>();
        Map<String, Double> bestMentionScore = new HashMap<>();
        for (SqliteStorage.ChatChunk ch : chunks) {
            double sim = ContextRetriever.similarity(queryVector, ch.vector());
            keepBetter(best, bestScore, ch, sim);
            if (mentioning.contains(key(ch.filePath(), ch.chunkIndex()))) {
                keepBetter(bestMention, bestMentionScore, ch, sim);
            }
        }
        List<Candidate> ranked = new ArrayList<>();
        for (String file : best.keySet()) {
            boolean mentioned = bestMention.containsKey(file);
            SqliteStorage.ChatChunk shown = mentioned ? bestMention.get(file) : best.get(file);
            double score = mentioned ? bestMentionScore.get(file) : bestScore.get(file);
            if (NamedNumbers.namedBy(nameOf(file), numbers)) {
                ranked.add(new Candidate(shown, score, Match.NAMED));
            } else if (mentioned) {
                ranked.add(new Candidate(shown, score, Match.MENTIONED));
            } else if (score >= threshold) {
                ranked.add(new Candidate(shown, score, Match.MEANING));
            }
        }
        Set<String> names = new HashSet<>();
        for (Candidate c : ranked) {
            names.add(nameOf(c.chunk().filePath()).toLowerCase(java.util.Locale.ROOT));
        }
        // A filed copy beside its original is one note answering twice, which reads as two sources
        // agreeing. The original stays: it is the one somebody edits.
        ranked.removeIf(c -> {
            String original = NamedNumbers.withoutFiledDay(nameOf(c.chunk().filePath()));
            return original != null && names.contains(original.toLowerCase(java.util.Locale.ROOT));
        });
        ranked.sort(Comparator.comparing((Candidate c) -> c.match().ordinal())
                .thenComparing(c -> !NamedNumbers.identifiedBy(nameOf(c.chunk().filePath()), numbers))
                .thenComparing(Comparator.comparingDouble(Candidate::score).reversed())
                .thenComparing(c -> c.chunk().filePath()));
        return ranked;
    }

    /**
     * The results to show, leaving room for meaning beside a number that is only carried.
     *
     * <p>A note that <em>is</em> the pull request asked for goes first without limit. Notes that
     * merely hold the number -- in their name or in a passage -- may take the list only as far as
     * half of it while there are notes close in meaning waiting: a number in a query is sometimes
     * incidental, and eight notes that happen to contain it are then eight wrong answers.
     */
    static List<Candidate> choose(List<Candidate> ranked, List<String> numbers, int limit) {
        List<Candidate> identified = new ArrayList<>();
        List<Candidate> carrying = new ArrayList<>();
        List<Candidate> meaning = new ArrayList<>();
        for (Candidate c : ranked) {
            if (c.match() == Match.MEANING) {
                meaning.add(c);
            } else if (c.match() == Match.NAMED
                    && NamedNumbers.identifiedBy(nameOf(c.chunk().filePath()), numbers)) {
                identified.add(c);
            } else {
                carrying.add(c);
            }
        }
        List<Candidate> out = new ArrayList<>(identified.subList(0, Math.min(identified.size(), limit)));
        int room = limit - out.size();
        int kept = Math.min(meaning.size(), limit / 2);
        out.addAll(carrying.subList(0, Math.min(carrying.size(), Math.max(room - kept, 0))));
        out.addAll(meaning.subList(0, Math.min(meaning.size(), limit - out.size())));
        return out;
    }

    private static void keepBetter(
            Map<String, SqliteStorage.ChatChunk> chunk,
            Map<String, Double> score,
            SqliteStorage.ChatChunk candidate,
            double sim) {
        Double prev = score.get(candidate.filePath());
        if (prev == null || sim > prev) {
            score.put(candidate.filePath(), sim);
            chunk.put(candidate.filePath(), candidate);
        }
    }

    private static Set<String> passagesMentioning(List<String> numbers) throws java.sql.SQLException {
        Set<String> out = new HashSet<>();
        for (String number : numbers) {
            List<SqliteStorage.Passage> holding = SqliteStorage.passagesContaining(number, COMMON_NUMBER);
            if (holding.size() > COMMON_NUMBER) {
                continue;
            }
            for (SqliteStorage.Passage p : holding) {
                if (NamedNumbers.mentions(p.content(), number)) {
                    out.add(key(p.filePath(), p.chunkIndex()));
                }
            }
        }
        return out;
    }

    static String key(String filePath, int chunkIndex) {
        return filePath + "#" + chunkIndex;
    }

    /** The last segment of a stored path, whichever separator the machine that stored it used. */
    private static String nameOf(String filePath) {
        int cut = Math.max(filePath.lastIndexOf('/'), filePath.lastIndexOf('\\'));
        return cut < 0 ? filePath : filePath.substring(cut + 1);
    }
}
