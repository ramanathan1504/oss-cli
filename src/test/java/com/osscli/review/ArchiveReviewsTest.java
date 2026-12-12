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
package com.osscli.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * That a review written as a note counts as a review.
 *
 * <p>It did not: the ledger held seventeen rows from four months earlier, 160 review notes had been
 * written since, and the answer to "is anyone waiting on me" was read from the seventeen.
 */
class ArchiveReviewsTest {

    private static String note(String state) {
        return "---\ntitle: \"PR #812 — Escape the delimiters\"\nkind: pr-review\ndate: 2026-10-21\n"
                + "author: someone\nurl: \"https://github.com/owner/name/pull/812\"\n"
                + (state == null ? "" : "pr_state: " + state + "\n")
                + "---\n\n# PR #812\n";
    }

    @Test
    @DisplayName("a review note names its pull request, and that is a recorded review")
    void aNoteIsARow() {
        ReviewLedger.Row row = ArchiveReviews.rowFrom(note("open"), "20261021-pr812.md", true);
        assertEquals("owner/name", row.repo);
        assertEquals(812, row.pr);
        assertEquals("2026-10-21", row.reviewed);
        assertEquals("someone", row.author);
        assertEquals("", row.head, "a note records no commit, so nothing can be called pushed since");
        assertEquals("20261021-pr812.md", row.note);
    }

    @Test
    @DisplayName("a review of something merged or closed is not waiting on anybody")
    void finishedIsLeftOut() {
        assertNull(ArchiveReviews.rowFrom(note("merged"), "a.md", true));
        assertNull(ArchiveReviews.rowFrom(note("MERGED"), "a.md", true));
        assertNull(ArchiveReviews.rowFrom(note("closed"), "a.md", true));
        assertEquals(812, ArchiveReviews.rowFrom(note(null), "a.md", true).pr);
    }

    @Test
    @DisplayName("a note that is not a review, or names no pull request, is not a row")
    void whatIsNotAReview() {
        assertNull(ArchiveReviews.rowFrom(note("open").replace("kind: pr-review", "kind: note"), "a.md", false));
        assertEquals(
                812, ArchiveReviews.rowFrom(note("open").replace("kind: pr-review", "kind: note"), "a.md", true).pr);
        assertNull(ArchiveReviews.rowFrom(note("open").replace("/pull/812", "/issues/812"), "a.md", true));
        assertNull(ArchiveReviews.rowFrom("no front matter at all", "a.md", true));
        assertNull(ArchiveReviews.rowFrom(null, "a.md", true));
    }

    @Test
    @DisplayName("the archive is walked, version control is not, and the newest note on a pull request wins")
    void theArchiveIsWalked(@TempDir Path archive) throws Exception {
        Path reviews = archive.resolve("Projects/topic/pr-reviews");
        Files.createDirectories(reviews);
        Files.writeString(reviews.resolve("first.md"), note("open"));
        Files.writeString(reviews.resolve("second.md"), note("open").replace("2026-10-21", "2026-10-30"));
        Files.writeString(reviews.resolve("merged.md"), note("merged").replace("812", "813"));
        Path hidden = archive.resolve(".git/pr-reviews");
        Files.createDirectories(hidden);
        Files.writeString(hidden.resolve("ghost.md"), note("open").replace("812", "999"));

        List<ReviewLedger.Row> rows = ArchiveReviews.rows(archive);

        assertEquals(1, rows.size());
        assertEquals("second.md", rows.get(0).note);
        assertEquals(List.of(), ArchiveReviews.rows(archive.resolve("missing")));
        assertEquals(List.of(), ArchiveReviews.rows(null));
    }
}
