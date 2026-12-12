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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The numbers a search names, and whether a note carries them.
 *
 * <p>A pull request or issue number is the one thing in a query that is not a matter of meaning. An
 * embedding model reads {@code pr 4270} as two tokens with almost no content, so the note called
 * {@code pr-04270-...} scored below fifty unrelated notes that happened to be about pull requests:
 * measured on a store of 4,105 notes, sixteen searches by number returned the note with that number
 * in its file name zero times. Term search missed it too, because {@code 04270} and {@code 4270}
 * are different tokens.
 *
 * <p>So a number is matched as a number -- leading zeros ignored, never inside a longer run of
 * digits -- and both rankings ask this class rather than each growing a rule of its own.
 */
public final class NamedNumbers {

    /**
     * A run of digits somebody typed as a number.
     *
     * <p>Not one glued to the end of a word: {@code someone1504} is an account name and
     * {@code sha256} is an algorithm, and reading either as a lookup filled the results with notes
     * that carried 1504 and pushed the ones the query meant off the list. {@code pr4270} and
     * {@code issue4270} are the exception, because that is how a pull request is typed in a hurry.
     */
    private static final Pattern DIGITS =
            Pattern.compile("(?i)(?:(?<![0-9a-z])|(?<=(?<![a-z])pr)|(?<=(?<![a-z])issue))[0-9]{3,9}(?![0-9])");

    /**
     * Two digits name nothing: {@code java 17} and {@code top 10} are about a version and a count,
     * and promoting every note with a 17 in its name above what the query meant would trade one
     * wrong answer for another.
     */
    private static final int FEWEST_DIGITS = 3;

    /**
     * A day stamp, in either spelling a note name carries.
     *
     * <p>Removed before a name is read for numbers: every dated note starts with the year, so a
     * query holding {@code 2026} would otherwise be "named" by most of the archive.
     */
    private static final Pattern DAY = Pattern.compile("(?<![0-9])(?:[0-9]{4}-[0-9]{2}-[0-9]{2}|20[0-9]{6})(?![0-9])");

    private NamedNumbers() {}

    /** Each distinct number in a query, without leading zeros, in the order it was typed. */
    public static List<String> in(String query) {
        Set<String> out = new LinkedHashSet<>();
        if (query != null) {
            Matcher m = DIGITS.matcher(DAY.matcher(query).replaceAll(" "));
            while (m.find()) {
                String bare = m.group().replaceFirst("^0+", "");
                if (bare.length() >= FEWEST_DIGITS) {
                    out.add(bare);
                }
            }
        }
        return new ArrayList<>(out);
    }

    /** Whether a note's file name carries every one of these numbers, day stamps aside. */
    public static boolean namedBy(String fileName, List<String> numbers) {
        if (fileName == null || numbers.isEmpty()) {
            return false;
        }
        String name = DAY.matcher(fileName).replaceAll(" ");
        for (String number : numbers) {
            if (!mentions(name, number)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a file name says it <em>is</em> one of these, rather than that it concerns one.
     *
     * <p>{@code pr-04270-apply-the-filter} is pull request 4270. {@code pr-00144-add-repros-for-4270}
     * carries the same number and is pull request 144, and on a real store it came back above the
     * note that was asked for. The word in front of the number is what tells them apart.
     */
    public static boolean identifiedBy(String fileName, List<String> numbers) {
        if (fileName == null) {
            return false;
        }
        String name = DAY.matcher(fileName).replaceAll(" ");
        for (String number : numbers) {
            if (Pattern.compile("(?i)(?<![a-z])(?:pr|pull|issues?)[-_ #]*0*" + Pattern.quote(number) + "(?![0-9])")
                    .matcher(name)
                    .find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * The name a dated copy was filed from, or null when the name carries no day in front.
     *
     * <p>{@code memory file} names its copy {@code <day>-<original name>}, so a copy and its
     * original are recognisable from their names alone.
     */
    public static String withoutFiledDay(String fileName) {
        if (fileName == null) {
            return null;
        }
        Matcher m = Pattern.compile("^[0-9]{4}-[0-9]{2}-[0-9]{2}-(.+)$").matcher(fileName);
        return m.matches() ? m.group(1) : null;
    }

    /** Whether text holds this number standing alone, zero-padded or not. */
    public static boolean mentions(String text, String number) {
        if (text == null || number == null || number.isEmpty()) {
            return false;
        }
        return Pattern.compile("(?<![0-9])0*" + Pattern.quote(number) + "(?![0-9])")
                .matcher(text)
                .find();
    }
}
