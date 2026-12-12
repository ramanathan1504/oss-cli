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

import com.osscli.memory.ArchiveNotes;
import com.osscli.memory.PackNotes;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The reviews written down as notes in the archive, read as recorded reviews.
 *
 * <p>The ledger records a review when {@code followup --record} is typed, and a review written as a
 * note never passes through that command. One store had seventeen ledger rows, the newest four
 * months old, beside 160 review notes written since -- and {@code hub} answered "nothing is
 * waiting on you" about the seventeen. The notes already say which pull request they are about, so
 * they are read rather than asked for again.
 *
 * <p>A note counts when it sits in a {@code pr-reviews} folder or calls itself a
 * {@code pr-review}, and names its pull request by URL. One that records the pull request as merged
 * or closed is left out: nobody is waiting on a review of something that is finished, and each row
 * kept costs three network calls.
 */
public final class ArchiveReviews {

    /** The folder review notes are filed in, under any topic. */
    public static final String FOLDER = "pr-reviews";

    private static final Pattern PULL = Pattern.compile("github\\.com/([\\w.-]+/[\\w.-]+)/pull/(\\d+)");

    private ArchiveReviews() {}

    /** Every open review note under an archive, newest note winning when two name one pull request. */
    public static List<ReviewLedger.Row> rows(Path archive) {
        Map<String, ReviewLedger.Row> out = new LinkedHashMap<>();
        if (archive == null || !Files.isDirectory(archive)) {
            return new ArrayList<>();
        }
        List<Path> notes;
        try (Stream<Path> walk = Files.walk(archive)) {
            notes = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .filter(p -> ArchiveNotes.notInsideADotDirectory(archive, p))
                    .sorted()
                    .toList();
        } catch (IOException | java.io.UncheckedIOException e) {
            return new ArrayList<>();
        }
        for (Path note : notes) {
            boolean inFolder = note.getParent() != null
                    && FOLDER.equals(note.getParent().getFileName().toString());
            String head;
            try {
                head = headOf(note);
            } catch (IOException e) {
                continue;
            }
            ReviewLedger.Row row = rowFrom(head, note.getFileName().toString(), inFolder);
            if (row == null) {
                continue;
            }
            String key = row.repo.toLowerCase(Locale.ROOT) + "#" + row.pr;
            ReviewLedger.Row seen = out.get(key);
            if (seen == null || row.reviewed.compareTo(seen.reviewed) > 0) {
                out.put(key, row);
            }
        }
        return new ArrayList<>(out.values());
    }

    /**
     * One note as a recorded review, or null when it is not an open review of a named pull request.
     *
     * @param inReviewFolder whether the note sits in a {@code pr-reviews} folder
     */
    static ReviewLedger.Row rowFrom(String text, String fileName, boolean inReviewFolder) {
        Map<String, String> front = PackNotes.frontMatter(text == null ? "" : text);
        if (!inReviewFolder && !"pr-review".equalsIgnoreCase(unquoted(front.get("kind")))) {
            return null;
        }
        Matcher pull = PULL.matcher(unquoted(front.get("url")));
        if (!pull.find()) {
            return null;
        }
        String state = unquoted(front.get("pr_state")).toLowerCase(Locale.ROOT);
        if (state.equals("merged") || state.equals("closed")) {
            return null;
        }
        ReviewLedger.Row row = new ReviewLedger.Row();
        row.repo = pull.group(1);
        try {
            row.pr = Integer.parseInt(pull.group(2));
        } catch (NumberFormatException e) {
            return null;
        }
        row.verdict = "note";
        row.reviewed = unquoted(front.get("date"));
        row.author = unquoted(front.get("author"));
        row.note = fileName;
        return row;
    }

    private static String unquoted(String value) {
        if (value == null) {
            return "";
        }
        String v = value.strip();
        if (v.length() >= 2 && (v.startsWith("\"") && v.endsWith("\"") || v.startsWith("'") && v.endsWith("'"))) {
            return v.substring(1, v.length() - 1);
        }
        return v;
    }

    /** The top of a note, which is all the front matter needs and a fraction of a long review. */
    private static String headOf(Path note) throws IOException {
        try (java.io.InputStream in = Files.newInputStream(note)) {
            return new String(in.readNBytes(4096), StandardCharsets.UTF_8);
        }
    }
}
