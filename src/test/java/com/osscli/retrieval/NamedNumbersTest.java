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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.osscli.model.Tier;
import com.osscli.storage.SqliteStorage;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * That a search by number finds the note with that number in its name.
 *
 * <p>It did not, by either ranking. Measured on a store of 4,105 notes: sixteen searches of the
 * shape {@code pr 4270}, each for a note whose file name held that number, returned that note in
 * the first eight results zero times.
 */
class NamedNumbersTest {

    @Test
    @DisplayName("a number is read out of a query without its leading zeros")
    void numbersInAQuery() {
        assertEquals(List.of("4270"), NamedNumbers.in("pr 4270"));
        assertEquals(List.of("843"), NamedNumbers.in("PR #0843 timeout"));
        assertEquals(List.of("4270", "4436"), NamedNumbers.in("4270 and 4436, then 4270 again"));
    }

    @Test
    @DisplayName("a version, a count and a date are not numbers anybody is looking up")
    void whatIsNotALookup() {
        assertEquals(List.of(), NamedNumbers.in("java 17 and the top 10"));
        assertEquals(List.of(), NamedNumbers.in("what changed on 2026-12-04"));
        assertEquals(List.of(), NamedNumbers.in("the note from 20261204"));
        assertEquals(List.of(), NamedNumbers.in("someone1504/site and sha256"));
        assertEquals(List.of("4270"), NamedNumbers.in("pr4270"));
        assertEquals(List.of("4270"), NamedNumbers.in("Issue4270 and spr4271"));
        assertEquals(List.of("3704"), NamedNumbers.in("PROJECT-3704 and #3704"));
        assertEquals(List.of(), NamedNumbers.in(""));
        assertEquals(List.of(), NamedNumbers.in(null));
    }

    @Test
    @DisplayName("a file name carries a number however it is padded")
    void namedByNumber() {
        List<String> asked = NamedNumbers.in("pr 4270");
        assertTrue(NamedNumbers.namedBy("pr-04270-apply-the-filter.md", asked));
        assertTrue(NamedNumbers.namedBy("project-pr-4270.md", asked));
        assertTrue(NamedNumbers.namedBy("20261204-project-pr4270-filter.md", asked));
        assertFalse(NamedNumbers.namedBy("pr-42701-something-else.md", asked));
        assertFalse(NamedNumbers.namedBy("pr-14270.md", asked));
        assertFalse(NamedNumbers.namedBy("notes-about-pull-requests.md", asked));
    }

    @Test
    @DisplayName("the day a note was filed does not name it")
    void aDateIsNotAName() {
        assertFalse(NamedNumbers.namedBy("2026-12-04-status-logger.md", NamedNumbers.in("issue 2026")));
        assertFalse(NamedNumbers.namedBy("20261204-status-logger.md", NamedNumbers.in("issue 1204")));
        assertFalse(NamedNumbers.namedBy("anything.md", List.of()));
    }

    @Test
    @DisplayName("every number asked for has to be in the name, not just one")
    void allOfThem() {
        List<String> asked = NamedNumbers.in("4185 4217");
        assertTrue(NamedNumbers.namedBy("4185-4217-approved-and-docs.md", asked));
        assertFalse(NamedNumbers.namedBy("pr-4185.md", asked));
    }

    @Test
    @DisplayName("the note named by the number outranks a closer note that is not")
    void namedBeatsMeaning() {
        List<SqliteStorage.ChatChunk> chunks = List.of(
                chunk("/notes/pull-requests-in-general.md", 0, 1.0, 0.0),
                chunk("/notes/pr-04270-apply-the-filter.md", 0, 0.0, 1.0),
                chunk("/notes/mentions-it.md", 0, 0.1, 1.0),
                chunk("/notes/mentions-it.md", 1, 0.9, 0.1),
                chunk("/notes/unrelated.md", 0, -1.0, 0.0));

        List<NoteRetriever.Candidate> ranked = NoteRetriever.rank(
                chunks,
                new double[] {1.0, 0.0},
                NamedNumbers.in("pr 4270"),
                Set.of(NoteRetriever.key("/notes/mentions-it.md", 0)),
                0.25);

        assertEquals(
                List.of(
                        "/notes/pr-04270-apply-the-filter.md",
                        "/notes/mentions-it.md",
                        "/notes/pull-requests-in-general.md"),
                ranked.stream().map(c -> c.chunk().filePath()).toList());
        assertEquals(NoteRetriever.Match.NAMED, ranked.get(0).match());
        assertEquals(NoteRetriever.Match.MENTIONED, ranked.get(1).match());
        assertEquals(0, ranked.get(1).chunk().chunkIndex(), "the passage shown is the one holding the number");
        assertEquals(NoteRetriever.Match.MEANING, ranked.get(2).match());
    }

    @Test
    @DisplayName("a query with no number in it is ranked by meaning alone, exactly as before")
    void noNumberChangesNothing() {
        List<SqliteStorage.ChatChunk> chunks = List.of(
                chunk("/notes/pr-04270-apply-the-filter.md", 0, 0.0, 1.0), chunk("/notes/close.md", 0, 1.0, 0.0));

        List<NoteRetriever.Candidate> ranked =
                NoteRetriever.rank(chunks, new double[] {1.0, 0.0}, NamedNumbers.in("lock ordering"), Set.of(), 0.25);

        assertEquals(1, ranked.size());
        assertEquals("/notes/close.md", ranked.get(0).chunk().filePath());
    }

    @Test
    @DisplayName("the note that is that pull request comes before one that only carries its number")
    void identityBeatsACarriedNumber() {
        List<String> asked = NamedNumbers.in("pr 4270");
        assertTrue(NamedNumbers.identifiedBy("pr-04270-apply-the-filter.md", asked));
        assertTrue(NamedNumbers.identifiedBy("20260907-project-pr4270-filter.md", asked));
        assertTrue(NamedNumbers.identifiedBy("project-issue-4270.md", asked));
        assertFalse(NamedNumbers.identifiedBy("pr-00144-add-repros-for-4270.md", asked));
        assertFalse(NamedNumbers.identifiedBy("spr-4270.md", asked));

        List<SqliteStorage.ChatChunk> chunks = List.of(
                chunk("/notes/pr-00144-add-repros-for-4270.md", 0, 1.0, 0.0),
                chunk("/notes/pr-04270-apply-the-filter.md", 0, 0.0, 1.0));

        List<NoteRetriever.Candidate> ranked =
                NoteRetriever.rank(chunks, new double[] {1.0, 0.0}, asked, Set.of(), 0.25);

        assertEquals(
                List.of("/notes/pr-04270-apply-the-filter.md", "/notes/pr-00144-add-repros-for-4270.md"),
                ranked.stream().map(c -> c.chunk().filePath()).toList());
    }

    @Test
    @DisplayName("a filed copy does not answer beside the note it was copied from")
    void aCopyIsNotASecondAnswer() {
        assertEquals("key-usage-guide.md", NamedNumbers.withoutFiledDay("2026-12-12-key-usage-guide.md"));
        assertEquals(null, NamedNumbers.withoutFiledDay("key-usage-guide.md"));
        assertEquals(null, NamedNumbers.withoutFiledDay("20261212-key-usage-guide.md"));

        List<SqliteStorage.ChatChunk> chunks = List.of(
                chunk("/store/2026-12-12-key-usage-guide.md", 0, 1.0, 0.0),
                chunk("/archive/security/key-usage-guide.md", 0, 0.9, 0.1),
                chunk("/archive/2026-11-05-triage-session.md", 0, 0.8, 0.1),
                chunk("/archive/2026-11-21-triage-session.md", 0, 0.7, 0.1));

        List<NoteRetriever.Candidate> ranked =
                NoteRetriever.rank(chunks, new double[] {1.0, 0.0}, List.of(), Set.of(), 0.25);

        assertEquals(
                List.of(
                        "/archive/security/key-usage-guide.md",
                        "/archive/2026-11-05-triage-session.md",
                        "/archive/2026-11-21-triage-session.md"),
                ranked.stream().map(c -> c.chunk().filePath()).toList(),
                "two dated notes with the same name are two notes; only a copy of an undated one is dropped");
    }

    @Test
    @DisplayName("notes that only carry the number leave half the list to notes close in meaning")
    void aCarriedNumberDoesNotTakeTheWholeList() {
        List<String> asked = NamedNumbers.in("the 1504 port change");
        List<SqliteStorage.ChatChunk> chunks = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) {
            chunks.add(chunk("/notes/page-on-1504-number-" + i + ".md", 0, 0.1, 1.0));
            chunks.add(chunk("/notes/about-the-port-change-" + i + ".md", 0, 1.0, 0.0));
        }

        List<NoteRetriever.Candidate> shown = NoteRetriever.choose(
                NoteRetriever.rank(chunks, new double[] {1.0, 0.0}, asked, Set.of(), 0.25), asked, 8);

        assertEquals(8, shown.size());
        assertEquals(
                4,
                shown.stream()
                        .filter(c -> c.match() == NoteRetriever.Match.NAMED)
                        .count());
        assertEquals(
                4,
                shown.stream()
                        .filter(c -> c.match() == NoteRetriever.Match.MEANING)
                        .count());
    }

    @Test
    @DisplayName("with nothing close in meaning, the notes carrying the number are all shown")
    void carriedNumbersFillAnEmptyList() {
        List<String> asked = NamedNumbers.in("1504");
        List<SqliteStorage.ChatChunk> chunks = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) {
            chunks.add(chunk("/notes/page-on-1504-number-" + i + ".md", 0, 0.0, 1.0));
        }

        List<NoteRetriever.Candidate> shown = NoteRetriever.choose(
                NoteRetriever.rank(chunks, new double[] {1.0, 0.0}, asked, Set.of(), 0.25), asked, 8);

        assertEquals(8, shown.size());
    }

    private static SqliteStorage.ChatChunk chunk(String path, int index, double x, double y) {
        return new SqliteStorage.ChatChunk(path, index, new double[] {x, y}, Tier.KNOWLEDGE);
    }
}
