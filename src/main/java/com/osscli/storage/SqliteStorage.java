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
package com.osscli.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.osscli.model.AiAnalysisResult;
import com.osscli.model.Issue;
import com.osscli.model.IssueEmbedding;
import com.osscli.model.IssueReference;
import com.osscli.model.Label;
import com.osscli.model.PrEvidence;
import com.osscli.model.PullRequestMarker;
import com.osscli.model.References;
import com.osscli.model.RepoIssue;
import com.osscli.model.Tier;
import com.osscli.model.TrendSnapshot;
import com.osscli.model.User;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SqliteStorage {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // Issue and cross-repository references are read by com.osscli.model.References, which is the
    // one place that decides what a reference is. JIRA keys are a different notation with different
    // rules, and stay here.
    private static final Pattern JIRA_KEY_PATTERN = Pattern.compile("\\b([A-Z]+-\\d+)\\b");

    // ==========================================
    // 1. Issues & Pull Requests Operations
    // ==========================================

    public static void saveIssues(String repository, List<Issue> issues) throws SQLException {
        if (issues == null || issues.isEmpty()) {
            return;
        }

        String insertIssueSql = """
                INSERT OR REPLACE INTO issues (
                    repository, number, title, body, state, comments, created_at, updated_at, is_pull_request, author, author_association
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                """;

        String deleteLabelsSql = "DELETE FROM labels WHERE repository = ? AND issue_number = ?;";
        String insertLabelSql = "INSERT INTO labels (repository, issue_number, label_name) VALUES (?, ?, ?);";

        String deleteLinksSql = "DELETE FROM cross_repo_links WHERE source_repo = ? AND source_number = ?;";
        String insertLinkSql = """
                INSERT OR REPLACE INTO cross_repo_links (
                    source_repo, source_number, target_repo, target_number, link_type
                ) VALUES (?, ?, ?, ?, ?);
                """;

        String deleteJiraSql = "DELETE FROM jira_mentions WHERE repository = ? AND issue_number = ?;";
        String insertJiraSql =
                "INSERT OR REPLACE INTO jira_mentions (repository, issue_number, jira_key) VALUES (?, ?, ?);";

        String deleteRefsSql = "DELETE FROM issue_references WHERE repository = ? AND from_number = ?;";
        String insertRefSql = "INSERT OR REPLACE INTO issue_references "
                + "(repository, from_number, kind, to_ref, to_repository, to_number, to_sha) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?);";

        try (Connection conn = DatabaseManager.getConnection()) {
            conn.setAutoCommit(false);

            try (PreparedStatement psIssue = conn.prepareStatement(insertIssueSql);
                    PreparedStatement psDelLabels = conn.prepareStatement(deleteLabelsSql);
                    PreparedStatement psLabel = conn.prepareStatement(insertLabelSql);
                    PreparedStatement psDelLinks = conn.prepareStatement(deleteLinksSql);
                    PreparedStatement psLink = conn.prepareStatement(insertLinkSql);
                    PreparedStatement psDelJira = conn.prepareStatement(deleteJiraSql);
                    PreparedStatement psJira = conn.prepareStatement(insertJiraSql);
                    PreparedStatement psDelRefs = conn.prepareStatement(deleteRefsSql);
                    PreparedStatement psRef = conn.prepareStatement(insertRefSql)) {

                for (Issue issue : issues) {
                    // A. Save Issue
                    psIssue.setString(1, repository);
                    psIssue.setLong(2, issue.number());
                    psIssue.setString(3, issue.title());
                    psIssue.setString(4, issue.body());
                    psIssue.setString(5, issue.state());
                    psIssue.setInt(6, issue.comments());
                    psIssue.setString(7, issue.created_at());
                    psIssue.setString(8, issue.updated_at());
                    psIssue.setBoolean(9, issue.isPullRequest());
                    psIssue.setString(10, issue.user() != null ? issue.user().login() : null);
                    psIssue.setString(11, issue.author_association());
                    psIssue.addBatch();

                    // B. Rebuild Labels
                    psDelLabels.setString(1, repository);
                    psDelLabels.setLong(2, issue.number());
                    psDelLabels.addBatch();

                    if (issue.labels() != null) {
                        for (Label label : issue.labels()) {
                            if (label != null && label.name() != null) {
                                psLabel.setString(1, repository);
                                psLabel.setLong(2, issue.number());
                                psLabel.setString(3, label.name());
                                psLabel.addBatch();
                            }
                        }
                    }

                    // C. Auto-Extract Dependency Links and reference edges
                    //
                    // One parser, two consumers. This used to hold its own pair of regexes over the
                    // raw title and body, which meant a second, laxer idea of what a reference is
                    // than the one retrieval uses -- and it read straight through fenced code, so a
                    // stack frame or a log line mentioning "#1" became an edge to a real issue.
                    // cross_repo_links keeps feeding the ecosystem report; issue_references is what
                    // retrieval follows, and it additionally records whether the author claimed to
                    // fix the thing, plus commits.
                    psDelLinks.setString(1, repository);
                    psDelLinks.setLong(2, issue.number());
                    psDelLinks.addBatch();
                    psDelRefs.setString(1, repository);
                    psDelRefs.setLong(2, issue.number());
                    psDelRefs.addBatch();

                    String textToScan = issue.title() + " " + (issue.body() == null ? "" : issue.body());

                    for (IssueReference ref : References.parse(textToScan, repository)) {
                        boolean selfRef = ref.toSha() == null
                                && ref.toNumber() == issue.number()
                                && repository.equals(ref.toRepository());
                        if (selfRef) {
                            continue;
                        }

                        psRef.setString(1, repository);
                        psRef.setLong(2, issue.number());
                        psRef.setString(3, ref.kind().name());
                        psRef.setString(4, ref.key());
                        psRef.setString(5, ref.toRepository());
                        psRef.setLong(6, ref.toNumber());
                        psRef.setString(7, ref.toSha());
                        psRef.addBatch();

                        // The dependency report is about issues pointing at issues; a commit is not
                        // one of those, and it has no number to record.
                        if (ref.toSha() == null) {
                            psLink.setString(1, repository);
                            psLink.setLong(2, issue.number());
                            psLink.setString(3, ref.toRepository());
                            psLink.setLong(4, ref.toNumber());
                            psLink.setString(5, "EXPLICIT_REFERENCE");
                            psLink.addBatch();
                        }
                    }

                    // D. Rebuild JIRA Mentions
                    psDelJira.setString(1, repository);
                    psDelJira.setLong(2, issue.number());
                    psDelJira.addBatch();

                    Matcher jiraMatcher = JIRA_KEY_PATTERN.matcher(textToScan);
                    while (jiraMatcher.find()) {
                        String jiraKey = jiraMatcher.group(1);
                        psJira.setString(1, repository);
                        psJira.setLong(2, issue.number());
                        psJira.setString(3, jiraKey);
                        psJira.addBatch();
                    }
                }

                psIssue.executeBatch();
                psDelLabels.executeBatch();
                psLabel.executeBatch();
                psDelLinks.executeBatch();
                psLink.executeBatch();
                psDelJira.executeBatch();
                psJira.executeBatch();
                // Deletes before inserts, as above: the edges are rebuilt from the body every time,
                // so an edited body that drops a reference drops the edge with it.
                psDelRefs.executeBatch();
                psRef.executeBatch();

                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        }
    }

    public static List<Issue> loadIssues(String repository) throws SQLException {
        return loadIssuesInternal(repository, false);
    }

    public static List<Issue> loadPullRequests(String repository) throws SQLException {
        return loadIssuesInternal(repository, true);
    }

    private static List<Issue> loadIssuesInternal(String repository, boolean isPullRequest) throws SQLException {
        String queryIssuesSql = "SELECT * FROM issues WHERE repository = ? AND is_pull_request = ?;";
        String queryLabelsSql = "SELECT issue_number, label_name FROM labels WHERE repository = ?;";

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement psIssues = conn.prepareStatement(queryIssuesSql);
                PreparedStatement psLabels = conn.prepareStatement(queryLabelsSql)) {

            // A. Fetch labels map
            psLabels.setString(1, repository);
            Map<Long, List<Label>> labelsMap = new HashMap<>();
            try (ResultSet rsLabels = psLabels.executeQuery()) {
                while (rsLabels.next()) {
                    long issueNum = rsLabels.getLong("issue_number");
                    String labelName = rsLabels.getString("label_name");
                    labelsMap.computeIfAbsent(issueNum, k -> new ArrayList<>()).add(new Label(labelName));
                }
            }

            // B. Fetch issues
            psIssues.setString(1, repository);
            psIssues.setBoolean(2, isPullRequest);
            List<Issue> results = new ArrayList<>();
            try (ResultSet rs = psIssues.executeQuery()) {
                while (rs.next()) {
                    long num = rs.getLong("number");
                    List<Label> labelsList = labelsMap.getOrDefault(num, List.of());

                    Issue issue = new Issue(
                            num,
                            rs.getString("title"),
                            rs.getString("body"),
                            rs.getString("state"),
                            rs.getInt("comments"),
                            rs.getString("created_at"),
                            rs.getString("updated_at"),
                            rs.getBoolean("is_pull_request") ? new PullRequestMarker() : null,
                            labelsList,
                            new User(rs.getString("author")),
                            rs.getString("author_association"),
                            repository // Pass repository string as html_url context
                            );
                    results.add(issue);
                }
            }
            return results;
        }
    }

    // ==========================================
    // 2. AI Analysis Operations
    // ==========================================

    public static void saveAiAnalysis(String repository, List<AiAnalysisResult> results) throws SQLException {
        if (results == null || results.isEmpty()) {
            return;
        }

        String sql =
                "INSERT OR REPLACE INTO ai_analysis (repository, issue_number, severity, confidence, reason) VALUES (?, ?, ?, ?, ?);";

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            conn.setAutoCommit(false);
            for (AiAnalysisResult r : results) {
                ps.setString(1, repository);
                ps.setLong(2, r.issueNumber());
                ps.setString(3, r.severity());
                ps.setDouble(4, r.confidence());
                ps.setString(5, r.reason());
                ps.addBatch();
            }
            ps.executeBatch();
            conn.commit();
        }
    }

    public static List<AiAnalysisResult> loadAiAnalysis(String repository) throws SQLException {
        String sql = "SELECT * FROM ai_analysis WHERE repository = ?;";
        List<AiAnalysisResult> results = new ArrayList<>();

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(new AiAnalysisResult(
                            rs.getLong("issue_number"),
                            rs.getString("severity"),
                            rs.getDouble("confidence"),
                            rs.getString("reason")));
                }
            }
        }
        return results;
    }

    // ==========================================
    // 3. Vector Embeddings Operations
    // ==========================================

    public static void saveEmbeddings(String repository, List<IssueEmbedding> results)
            throws SQLException, IOException {
        if (results == null || results.isEmpty()) {
            return;
        }

        saveEmbeddings(repository, results, null);
    }

    /**
     * @param embeddingModel the model that produced these vectors; recorded so a later model
     *     swap is detectable instead of silently mixing incomparable coordinate spaces.
     */
    public static void saveEmbeddings(String repository, List<IssueEmbedding> results, String embeddingModel)
            throws SQLException, IOException {
        if (results == null || results.isEmpty()) {
            return;
        }

        String sql =
                "INSERT OR REPLACE INTO embeddings (repository, issue_number, vector, embedding_model, embedding_dim) VALUES (?, ?, ?, ?, ?);";

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            conn.setAutoCommit(false);
            for (IssueEmbedding emb : results) {
                ps.setString(1, repository);
                ps.setLong(2, emb.issueNumber());
                String jsonVector = MAPPER.writeValueAsString(emb.vector());
                ps.setString(3, jsonVector);
                ps.setString(4, embeddingModel);
                ps.setInt(5, emb.vector() == null ? 0 : emb.vector().length);
                ps.addBatch();
            }
            ps.executeBatch();
            conn.commit();
        }
    }

    /**
     * Issue numbers in {@code repository} that already carry a vector from {@code embeddingModel}.
     *
     * <p>Returns numbers rather than vectors because the caller only needs to know what is missing, and a repository
     * with thousands of issues would otherwise pull thousands of full vectors off disk to answer a set-membership
     * question.
     *
     * <p>Rows written by a different model are reported as absent. Vectors from two models occupy unrelated coordinate
     * spaces, so keeping the stale ones would mean ranking distances that cannot be compared. Rows predating the
     * {@code embedding_model} column (written as NULL) are treated the same way -- unknown provenance is not a match.
     */
    public static Set<Long> loadEmbeddedIssueNumbers(String repository, String embeddingModel) throws SQLException {
        String sql = "SELECT issue_number FROM embeddings WHERE repository = ? AND embedding_model = ?;";
        Set<Long> numbers = new HashSet<>();

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.setString(2, embeddingModel);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    numbers.add(rs.getLong("issue_number"));
                }
            }
        }
        return numbers;
    }

    // ==========================================
    // Repository profile
    // ==========================================

    public static void saveRepoProfile(com.osscli.model.RepoProfile p) throws SQLException {
        String sql = "INSERT OR REPLACE INTO repo_profile (repository, primary_language, build_system, "
                + "target_version, min_version, conventions_json, docs_json, summary, built_at) "
                + "VALUES (?,?,?,?,?,?,?,?, CURRENT_TIMESTAMP);";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, p.repository());
            ps.setString(2, p.primaryLanguage());
            ps.setString(3, p.buildSystem());
            ps.setString(4, p.targetVersion());
            ps.setString(5, p.minVersion());
            ps.setString(6, p.conventionsJson());
            ps.setString(7, p.docsJson());
            ps.setString(8, p.summary());
            ps.executeUpdate();
        }
    }

    public static com.osscli.model.RepoProfile loadRepoProfile(String repository) throws SQLException {
        String sql = "SELECT * FROM repo_profile WHERE repository = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new com.osscli.model.RepoProfile(
                        rs.getString("repository"),
                        rs.getString("primary_language"),
                        rs.getString("build_system"),
                        rs.getString("target_version"),
                        rs.getString("min_version"),
                        rs.getString("conventions_json"),
                        rs.getString("docs_json"),
                        rs.getString("summary"));
            }
        }
    }

    // ==========================================
    // Pull request evidence cache
    // ==========================================

    public static void savePrEvidence(PrEvidence e) throws SQLException {
        String sql = "INSERT OR REPLACE INTO pr_cache (repository, pr_number, head_sha, title, author, state, "
                + "base_ref, body, commits_json, files_json, diff, reviews_json, comments_json, checks_json, "
                + "additions, deletions, changed_files, fetched_at) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, CURRENT_TIMESTAMP);";

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, e.repository());
            ps.setLong(2, e.prNumber());
            ps.setString(3, e.headSha());
            ps.setString(4, e.title());
            ps.setString(5, e.author());
            ps.setString(6, e.state());
            ps.setString(7, e.baseRef());
            ps.setString(8, e.body());
            ps.setString(9, e.commitsJson());
            ps.setString(10, e.filesJson());
            ps.setString(11, e.diff());
            ps.setString(12, e.reviewsJson());
            ps.setString(13, e.commentsJson());
            ps.setString(14, e.checksJson());
            ps.setInt(15, e.additions());
            ps.setInt(16, e.deletions());
            ps.setInt(17, e.changedFiles());
            ps.executeUpdate();
        }
    }

    /** Cached evidence for this exact commit, or null. A different head SHA is a miss, never a stale hit. */
    public static PrEvidence loadPrEvidence(String repository, long prNumber, String headSha) throws SQLException {
        String sql = "SELECT * FROM pr_cache WHERE repository = ? AND pr_number = ? AND head_sha = ?;";

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.setLong(2, prNumber);
            ps.setString(3, headSha);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new PrEvidence(
                        rs.getString("repository"),
                        rs.getLong("pr_number"),
                        rs.getString("head_sha"),
                        rs.getString("title"),
                        rs.getString("author"),
                        rs.getString("state"),
                        rs.getString("base_ref"),
                        rs.getString("body"),
                        rs.getString("commits_json"),
                        rs.getString("files_json"),
                        rs.getString("diff"),
                        rs.getString("reviews_json"),
                        rs.getString("comments_json"),
                        rs.getString("checks_json"),
                        rs.getInt("additions"),
                        rs.getInt("deletions"),
                        rs.getInt("changed_files"));
            }
        }
    }

    /**
     * Vectors for one repository that the current embedder can actually be compared against.
     *
     * <p>Filtered by {@code embedding_model}, and that filter is not optional. Vectors from two
     * models share no axes, so a similarity between them is arithmetic without meaning -- and
     * because the models this tool has used are all 384 dimensions, nothing about the shape gives
     * the mix away. It does not error, it does not warn, it just ranks the wrong thing first.
     *
     * <p>Rows from a superseded model are left in place rather than deleted: the next sync re-embeds
     * what is missing, and until it does, an old row costs nothing but a little disk.
     */
    public static List<IssueEmbedding> loadEmbeddings(String repository) throws SQLException, IOException {
        String sql = "SELECT * FROM embeddings WHERE repository = ? AND embedding_model = ?;";
        List<IssueEmbedding> results = new ArrayList<>();

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.setString(2, com.osscli.Defaults.EMBEDDING_MODEL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long num = rs.getLong("issue_number");
                    String jsonVector = rs.getString("vector");
                    double[] vector = MAPPER.readValue(jsonVector, double[].class);
                    results.add(new IssueEmbedding(repository, num, vector));
                }
            }
        }
        return results;
    }

    // ==========================================
    // 3b. Reference edges between issues, PRs and commits
    // ==========================================

    /**
     * Replace the references written by one issue.
     *
     * <p>Delete-then-insert rather than merge, because an edited body can remove a reference and a
     * merge would keep it forever. The edges are derived data; the body is the truth.
     */
    public static void saveReferences(String repository, long fromNumber, List<IssueReference> refs)
            throws SQLException {
        try (Connection conn = DatabaseManager.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement del =
                    conn.prepareStatement("DELETE FROM issue_references WHERE repository = ? AND from_number = ?;")) {
                del.setString(1, repository);
                del.setLong(2, fromNumber);
                del.executeUpdate();
            }
            if (!refs.isEmpty()) {
                String sql = "INSERT OR REPLACE INTO issue_references "
                        + "(repository, from_number, kind, to_ref, to_repository, to_number, to_sha) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?);";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    for (IssueReference r : refs) {
                        ps.setString(1, repository);
                        ps.setLong(2, fromNumber);
                        ps.setString(3, r.kind().name());
                        ps.setString(4, r.key());
                        ps.setString(5, r.toRepository());
                        ps.setLong(6, r.toNumber());
                        ps.setString(7, r.toSha());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
            conn.commit();
        }
    }

    /** What this issue points at. */
    public static List<IssueReference> loadReferences(String repository, long fromNumber) throws SQLException {
        String sql = "SELECT kind, to_repository, to_number, to_sha FROM issue_references "
                + "WHERE repository = ? AND from_number = ?;";
        return readRefs(sql, repository, fromNumber);
    }

    /**
     * What points at this issue.
     *
     * <p>The direction that matters most in practice and is never written down: an issue does not
     * know which pull request closed it, because the claim lives in the pull request.
     */
    public static List<IssueReference> loadReferencedBy(String repository, long number) throws SQLException {
        String sql = "SELECT kind, repository AS to_repository, from_number AS to_number, "
                + "NULL AS to_sha FROM issue_references WHERE to_repository = ? AND to_number = ?;";
        return readRefs(sql, repository, number);
    }

    private static List<IssueReference> readRefs(String sql, String repository, long number) throws SQLException {
        List<IssueReference> out = new ArrayList<>();
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.setLong(2, number);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new IssueReference(
                            IssueReference.Kind.of(rs.getString("kind")),
                            rs.getString("to_repository"),
                            rs.getLong("to_number"),
                            rs.getString("to_sha")));
                }
            }
        }
        return out;
    }

    // ==========================================
    // 4. Historical Snapshots & Sync State Operations
    // ==========================================

    public static void saveTrendSnapshot(String repository, TrendSnapshot snapshot) throws SQLException {
        if (snapshot == null) {
            return;
        }

        String sql = """
                INSERT OR REPLACE INTO snapshots (
                    repository, date, critical_issues, high_priority, stale_prs, duplicate_clusters
                ) VALUES (?, ?, ?, ?, ?, ?);
                """;

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.setString(2, snapshot.date());
            ps.setInt(3, snapshot.criticalIssues());
            ps.setInt(4, snapshot.highPriority());
            ps.setInt(5, snapshot.stalePrs());
            ps.setInt(6, snapshot.duplicateClusters());
            ps.executeUpdate();
        }
    }

    public static List<TrendSnapshot> loadTrendSnapshots(String repository) throws SQLException {
        String sql = "SELECT * FROM snapshots WHERE repository = ? ORDER BY date ASC;";
        List<TrendSnapshot> results = new ArrayList<>();

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(new TrendSnapshot(
                            rs.getString("date"),
                            rs.getInt("critical_issues"),
                            rs.getInt("high_priority"),
                            rs.getInt("stale_prs"),
                            rs.getInt("duplicate_clusters")));
                }
            }
        }
        return results;
    }

    public static String loadLastSyncedAt(String repository) throws SQLException {
        String sql = "SELECT last_synced_at FROM monitored_repositories WHERE repository = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("last_synced_at");
                }
            }
        }
        return null;
    }

    public static void updateLastSyncedAt(String repository, String timestamp) throws SQLException {
        String sql = "UPDATE monitored_repositories SET last_synced_at = ? WHERE repository = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, timestamp);
            ps.setString(2, repository);
            ps.executeUpdate();
        }
    }

    // ==========================================
    // 5. Ecosystem & Downstream Links Operations
    // ==========================================

    public static List<com.osscli.model.JiraBridgeLink> loadJiraBridges(String repository) throws SQLException {
        String sql = """
                SELECT a.issue_number AS local_number, b.repository AS external_repo, b.issue_number AS external_number, a.jira_key
                FROM jira_mentions a
                JOIN jira_mentions b ON a.jira_key = b.jira_key
                WHERE a.repository = ?
                  AND b.repository != ?
                  AND a.jira_key NOT IN (
                      'UTF-8', 'UTF-16', 'JDK-17', 'JDK-21', 'JDK-8', 'JDK-11',
                      'SHA-256', 'SHA-1', 'LICENSE-2', 'ISO-8859'
                  );
                """;
        List<com.osscli.model.JiraBridgeLink> results = new ArrayList<>();
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.setString(2, repository);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(new com.osscli.model.JiraBridgeLink(
                            rs.getLong("local_number"),
                            rs.getString("external_repo"),
                            rs.getLong("external_number"),
                            rs.getString("jira_key")));
                }
            }
        }
        return results;
    }

    public static List<String> loadInboundLinks(String repository) throws SQLException {
        String sql = """
                SELECT source_repo, source_number, target_number
                FROM cross_repo_links
                WHERE target_repo = ? AND source_repo != ?;
                """;
        List<String> results = new ArrayList<>();
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.setString(2, repository);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(String.format(
                            "**%s#%d** references our Issue **#%d**",
                            rs.getString("source_repo"), rs.getLong("source_number"), rs.getLong("target_number")));
                }
            }
        }
        return results;
    }

    public static List<String> loadOutboundLinks(String repository) throws SQLException {
        String sql = """
                SELECT source_number, target_repo, target_number
                FROM cross_repo_links
                WHERE source_repo = ? AND target_repo != ?;
                """;
        List<String> results = new ArrayList<>();
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.setString(2, repository);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(String.format(
                            "Our Issue **#%d** references **%s#%d**",
                            rs.getLong("source_number"), rs.getString("target_repo"), rs.getLong("target_number")));
                }
            }
        }
        return results;
    }

    /**
     * Keep one comment, if the author wrote it.
     *
     * <p>Filtered here rather than at the call site so there is one answer to "is this mine?" —
     * the caller is a harvest loop that already has three other jobs, and a second copy of this
     * rule is how the two would come to disagree about, say, case.
     *
     * <p>{@code INSERT OR REPLACE} on the comment id: harvest runs daily and re-reads the same
     * threads, and an edited comment should be the edited text rather than a second row of the
     * same person saying nearly the same thing twice.
     *
     * @return true when a comment of the author's was stored
     */
    public static boolean saveAuthoredComment(
            String author, String repository, long issueNumber, java.util.Map<String, Object> raw) {
        if (author == null || raw == null) {
            return false;
        }
        Object user = raw.get("user");
        String who =
                user instanceof java.util.Map<?, ?> m && m.get("login") != null ? String.valueOf(m.get("login")) : null;
        if (who == null || !who.equalsIgnoreCase(author.trim())) {
            return false;
        }
        Object id = raw.get("id");
        String body =
                raw.get("body") == null ? "" : String.valueOf(raw.get("body")).strip();
        if (id == null || body.isEmpty()) {
            return false;
        }
        String sql = "INSERT OR REPLACE INTO authored_comment "
                + "(comment_id, repository, issue_number, author, body, created_at) VALUES (?, ?, ?, ?, ?, ?);";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, Long.parseLong(String.valueOf(id)));
            ps.setString(2, repository);
            ps.setLong(3, issueNumber);
            ps.setString(4, who);
            ps.setString(5, body);
            ps.setString(6, raw.get("created_at") == null ? null : String.valueOf(raw.get("created_at")));
            ps.executeUpdate();
            return true;
        } catch (Exception e) {
            // One unstorable comment must not end a harvest that is otherwise working.
            return false;
        }
    }

    /**
     * The only author whose comments are stored, when there is exactly one.
     *
     * <p>{@code oss memory harvest <name>} takes the username as an argument and stores comments
     * under it, while {@code profile --me} reads {@code github.username} from config. Run harvest
     * without ever running {@code oss setup} and the two never meet: 231 comments in the table and
     * "Nothing of yours was found to measure" on screen, which reads as the harvest having failed.
     *
     * <p>Only when there is exactly one. Two authors in this table means somebody harvested for
     * more than one person, and guessing which of them is "you" is the kind of confident wrong
     * answer that is worse than the question.
     */
    public static String soleCommentAuthor() {
        // GROUP BY, not COUNT(DISTINCT ...) OVER (): SQLite refuses DISTINCT inside a window
        // function outright ("DISTINCT is not supported for window functions"), and the catch below
        // turned that into a silent null -- 231 stored comments reported as "nothing of yours was
        // found". Two rows is the answer to "is there more than one author", and needs no window.
        String sql = "SELECT author FROM authored_comment GROUP BY author LIMIT 2;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            String only = rs.getString("author");
            return rs.next() ? null : only;
        } catch (Exception ignored) {
            // Same rule as everything else here: a decoration never fails the command it decorates.
        }
        return null;
    }

    /** Every comment this author wrote, longest-lived first. Empty rather than throwing. */
    public static List<String> loadAuthoredComments(String author) {
        List<String> out = new ArrayList<>();
        if (author == null || author.isBlank()) {
            return out;
        }
        String sql = "SELECT body FROM authored_comment WHERE author = ? AND length(body) > 80;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, author.trim());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        } catch (Exception ignored) {
            // A voice profile decorates other work; the command that needed the corpus reports it.
        }
        return out;
    }

    // ==========================================
    // 6. Monitored Repositories Operations
    // ==========================================

    public static List<String> loadMonitoredRepositories() throws SQLException {
        String sql = "SELECT repository FROM monitored_repositories WHERE enabled = 1;";
        List<String> results = new ArrayList<>();
        try (Connection conn = DatabaseManager.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                results.add(rs.getString("repository"));
            }
        }
        return results;
    }

    public static void saveMonitoredRepository(String repository, boolean enabled) throws SQLException {
        String sql = "INSERT OR REPLACE INTO monitored_repositories (repository, enabled) VALUES (?, ?);";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.setBoolean(2, enabled);
            ps.executeUpdate();
        }
    }

    public static void deleteMonitoredRepository(String repository) throws SQLException {
        String sql = "DELETE FROM monitored_repositories WHERE repository = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.executeUpdate();
        }
    }

    // ==========================================
    // 7. Global Multi-Repo Operations
    // ==========================================

    /**
     * Every repository's vectors, filtered to the current embedder for the same reason as {@link
     * #loadEmbeddings(String)} -- more so here, because a global search is exactly where vectors
     * written by different models at different times would otherwise meet.
     */
    public static List<IssueEmbedding> loadAllEmbeddings() throws SQLException, IOException {
        String sql = "SELECT * FROM embeddings WHERE embedding_model = ?;";
        List<IssueEmbedding> results = new ArrayList<>();

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, com.osscli.Defaults.EMBEDDING_MODEL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String repo = rs.getString("repository");
                    long num = rs.getLong("issue_number");
                    String jsonVector = rs.getString("vector");
                    double[] vector = MAPPER.readValue(jsonVector, double[].class);
                    results.add(new IssueEmbedding(repo, num, vector));
                }
            }
        }
        return results;
    }

    public static List<RepoIssue> loadAllIssues() throws SQLException {
        return loadAllIssuesInternal(false);
    }

    public static List<RepoIssue> loadAllPullRequests() throws SQLException {
        return loadAllIssuesInternal(true);
    }

    private static List<RepoIssue> loadAllIssuesInternal(boolean isPullRequest) throws SQLException {
        String queryIssuesSql = "SELECT * FROM issues WHERE is_pull_request = ?;";
        String queryLabelsSql = "SELECT repository, issue_number, label_name FROM labels;";

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement psIssues = conn.prepareStatement(queryIssuesSql);
                PreparedStatement psLabels = conn.prepareStatement(queryLabelsSql)) {

            // Fetch and group labels in memory by composite key (repository + "_" + issue_number)
            Map<String, List<Label>> labelsMap = new HashMap<>();
            try (ResultSet rsLabels = psLabels.executeQuery()) {
                while (rsLabels.next()) {
                    String repo = rsLabels.getString("repository");
                    long issueNum = rsLabels.getLong("issue_number");
                    String labelName = rsLabels.getString("label_name");
                    labelsMap
                            .computeIfAbsent(repo + "_" + issueNum, k -> new ArrayList<>())
                            .add(new Label(labelName));
                }
            }

            psIssues.setBoolean(1, isPullRequest);
            List<RepoIssue> results = new ArrayList<>();
            try (ResultSet rs = psIssues.executeQuery()) {
                while (rs.next()) {
                    long num = rs.getLong("number");
                    String repo = rs.getString("repository");
                    List<Label> labelsList = labelsMap.getOrDefault(repo + "_" + num, List.of());

                    // Reconstruct Issue passing the repository column as the 12th parameter (html_url)
                    Issue issue = new Issue(
                            num,
                            rs.getString("title"),
                            rs.getString("body"),
                            rs.getString("state"),
                            rs.getInt("comments"),
                            rs.getString("created_at"),
                            rs.getString("updated_at"),
                            rs.getBoolean("is_pull_request") ? new PullRequestMarker() : null,
                            labelsList,
                            new User(rs.getString("author")),
                            rs.getString("author_association"),
                            repo // Pass repository string as html_url context
                            );
                    results.add(new RepoIssue(repo, issue));
                }
            }
            return results;
        }
    }

    // ==========================================
    // 8. System Configuration Operations
    // ==========================================

    public static String loadConfig(String key) throws SQLException {
        String sql = "SELECT value FROM system_config WHERE key = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("value");
                }
            }
        }
        return null;
    }

    public static void saveConfig(String key, String value) throws SQLException {
        String sql = "INSERT OR REPLACE INTO system_config (key, value) VALUES (?, ?);";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    // ==========================================
    // 9. Personal Code Footprint Operations
    // ==========================================

    public static void savePersonalCodeFootprint(String repository, long issueNumber, List<String> filePaths)
            throws SQLException {
        String deleteSql = "DELETE FROM personal_code_footprint WHERE repository = ? AND issue_number = ?;";
        String insertSql =
                "INSERT OR REPLACE INTO personal_code_footprint (repository, issue_number, file_path) VALUES (?, ?, ?);";

        try (Connection conn = DatabaseManager.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement psDel = conn.prepareStatement(deleteSql);
                    PreparedStatement psIns = conn.prepareStatement(insertSql)) {

                psDel.setString(1, repository);
                psDel.setLong(2, issueNumber);
                psDel.executeUpdate();

                for (String path : filePaths) {
                    psIns.setString(1, repository);
                    psIns.setLong(2, issueNumber);
                    psIns.setString(3, path);
                    psIns.addBatch();
                }

                psIns.executeBatch();
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        }
    }

    public static List<String> loadPersonalCodeFootprint(String repository) throws SQLException {
        String sql = "SELECT DISTINCT file_path FROM personal_code_footprint WHERE repository = ?;";
        List<String> results = new ArrayList<>();
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(rs.getString("file_path"));
                }
            }
        }
        return results;
    }
    // ==========================================
    // 10. Personal Developer Memory Operations
    // ==========================================

    public static boolean hasPersonalPrMemory(String repository, long prNumber) throws SQLException {
        String sql = "SELECT 1 FROM personal_pr_memory WHERE repository = ? AND pr_number = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.setLong(2, prNumber);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    public static void savePersonalPrMemory(
            String repository, long prNumber, String filesChanged, String generatedStory, double[] vector)
            throws SQLException, IOException {
        savePersonalPrMemory(repository, prNumber, filesChanged, generatedStory, vector, null);
    }

    public static void savePersonalPrMemory(
            String repository,
            long prNumber,
            String filesChanged,
            String generatedStory,
            double[] vector,
            String embeddingModel)
            throws SQLException, IOException {
        String sql =
                "INSERT OR REPLACE INTO personal_pr_memory (repository, pr_number, files_changed, generated_story, vector, embedding_model, embedding_dim) VALUES (?, ?, ?, ?, ?, ?, ?);";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, repository);
            ps.setLong(2, prNumber);
            ps.setString(3, filesChanged);
            ps.setString(4, generatedStory);
            ps.setString(5, MAPPER.writeValueAsString(vector));
            ps.setString(6, embeddingModel);
            ps.setInt(7, vector == null ? 0 : vector.length);
            ps.executeUpdate();
        }
    }

    public static long loadPersonalChatLastModified(String filePath) throws SQLException {
        String sql = "SELECT last_modified FROM personal_chat_memory WHERE file_path = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, filePath);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong("last_modified");
                }
            }
        }
        return -1;
    }

    public static void savePersonalChatMemory(
            String filePath, String fileName, long lastModified, String content, double[] vector, String embeddingModel)
            throws SQLException, IOException {
        // Read from the note itself rather than passed in, so every caller records it and none has to
        // remember to. It is re-read on every write, which is what makes promotion automatic: take
        // part in a thread you had only collected, and the next harvest and sync move it across.
        com.osscli.model.Provenance from = com.osscli.model.Provenance.of(content);
        String sql = "INSERT OR REPLACE INTO personal_chat_memory "
                + "(file_path, file_name, last_modified, content, vector, embedding_model, embedding_dim, tier,"
                + " sessions, tool) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?);";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, filePath);
            ps.setString(2, fileName);
            ps.setLong(3, lastModified);
            ps.setString(4, content);
            ps.setString(5, MAPPER.writeValueAsString(vector));
            ps.setString(6, embeddingModel);
            ps.setInt(7, vector == null ? 0 : vector.length);
            ps.setString(8, Tier.of(content).name());
            // Read from the note for the same reason the tier is: a note that says which
            // conversation it came from should answer that wherever it is found, and no caller
            // should have to remember to pass it.
            ps.setString(9, from.sessions());
            ps.setString(10, from.tool());
            ps.executeUpdate();
        }
    }

    /**
     * The embedding model that produced the stored vector for this file, or null when the row
     * predates provenance tracking. Null is treated as stale so the row is re-embedded.
     */
    /**
     * Indexed notes whose text carries a term, as file name to content.
     *
     * <p>Read from the corpus rather than by walking the archive. The notes are already here with
     * their content, and a cloud-synced folder answers a full-text walk in minutes -- iCloud
     * downloads each file it is asked to read -- where this answers in milliseconds.
     *
     * <p>LIKE rather than the vector index on purpose: a digest groups by a declared topic, and a
     * declared term either appears in a note or it does not. Ranking by meaning would put a note
     * about something adjacent into a page whose whole claim is that it is about this.
     */
    public static java.util.Map<String, String> notesContaining(String term) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        String sql =
                "SELECT file_name, content FROM personal_chat_memory " + "WHERE content LIKE ? ORDER BY file_name;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, "%" + term + "%");
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString("file_name"), rs.getString("content"));
                }
            }
        } catch (SQLException e) {
            // A digest of nothing is a truthful answer to an unreadable store; failing the whole
            // command because one term could not be looked up is not.
            System.err.println("  (could not read notes containing '" + term + "': " + e.getMessage() + ")");
        }
        return out;
    }

    public static String loadPersonalChatEmbeddingModel(String filePath) throws SQLException {
        String sql = "SELECT embedding_model FROM personal_chat_memory WHERE file_path = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, filePath);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("embedding_model") : null;
            }
        }
    }

    /** Every note path the index holds, so a caller can check which of them still exist. */
    public static List<String> indexedNotePaths() throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT file_path FROM personal_chat_memory;");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    /**
     * Forget one note entirely -- its record and every passage of it.
     *
     * <p>Needed because a note that moves is a note indexed twice. Renaming a folder of 541 notes
     * left 541 rows pointing at paths that no longer exist and 541 more at the new ones, all
     * holding identical text, all competing to answer the same question. Nothing removed the first
     * set, because nothing had ever removed anything.
     */
    public static void forgetNote(String filePath) throws SQLException {
        try (Connection conn = DatabaseManager.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement a = conn.prepareStatement("DELETE FROM personal_chat_chunk WHERE file_path = ?;");
                    PreparedStatement b =
                            conn.prepareStatement("DELETE FROM personal_chat_memory WHERE file_path = ?;")) {
                a.setString(1, filePath);
                a.executeUpdate();
                b.setString(1, filePath);
                b.executeUpdate();
            }
            conn.commit();
        }
    }

    /** One embedded passage of a note: which note it came from, where in it, and whose work it is. */
    public record ChatChunk(String filePath, int chunkIndex, double[] vector, Tier tier) {}

    /** Replaces every stored passage for one note. Chunk counts change as notes are edited. */
    public static void savePersonalChatChunks(
            String filePath, List<String> passages, List<double[]> vectors, String embeddingModel)
            throws SQLException, IOException {
        String del = "DELETE FROM personal_chat_chunk WHERE file_path = ?;";
        String ins =
                "INSERT OR REPLACE INTO personal_chat_chunk (file_path, chunk_index, content, vector, embedding_model, embedding_dim) VALUES (?, ?, ?, ?, ?, ?);";
        try (Connection conn = DatabaseManager.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement psDel = conn.prepareStatement(del)) {
                psDel.setString(1, filePath);
                psDel.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(ins)) {
                for (int i = 0; i < passages.size(); i++) {
                    double[] v = vectors.get(i);
                    ps.setString(1, filePath);
                    ps.setInt(2, i);
                    ps.setString(3, passages.get(i));
                    ps.setBytes(4, PackedVector.pack(v));
                    ps.setString(5, embeddingModel);
                    ps.setInt(6, v == null ? 0 : v.length);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            conn.commit();
        }
    }

    /**
     * The same, for a note known only by its file name.
     *
     * <p>A search result carries the name, not the path. Two notes in two folders can share a name,
     * and a resume command built from the wrong one of them opens somebody's other conversation --
     * so an ambiguous name answers nothing rather than guessing between them.
     */
    public static com.osscli.model.Provenance provenanceOfNoteNamed(String fileName) {
        String sql = "SELECT DISTINCT sessions, tool FROM personal_chat_memory "
                + "WHERE file_name = ? AND sessions IS NOT NULL AND sessions != '';";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fileName);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return com.osscli.model.Provenance.none();
                }
                com.osscli.model.Provenance only = new com.osscli.model.Provenance(
                        rs.getString(1), rs.getString(2) == null ? "" : rs.getString(2));
                return rs.next() ? com.osscli.model.Provenance.none() : only;
            }
        } catch (Exception e) {
            return com.osscli.model.Provenance.none();
        }
    }

    /**
     * The conversation a note came out of, or nothing when it did not come from one.
     *
     * <p>Looked up by path, because that is what a search result carries: the ranking is over
     * passages and a passage knows its file, so this is the step between "here is the note" and
     * "here is the command that reopens the session it came from".
     */
    public static com.osscli.model.Provenance provenanceOf(String filePath) {
        String sql = "SELECT sessions, tool FROM personal_chat_memory WHERE file_path = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, filePath);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String sessions = rs.getString(1);
                    String tool = rs.getString(2);
                    if (sessions != null && !sessions.isBlank()) {
                        return new com.osscli.model.Provenance(sessions, tool == null ? "" : tool);
                    }
                }
            }
        } catch (Exception e) {
            // A store that predates the columns answers nothing, which is the same answer as a
            // note that came from no session -- and both are fine to show as no resume line.
            return com.osscli.model.Provenance.none();
        }
        return com.osscli.model.Provenance.none();
    }

    /**
     * How many notes have passages in the index.
     *
     * <p>The honest denominator for a search by meaning. {@code memory search} used to report the
     * number of markdown files it could see on disk while ranking a corpus of 65 -- the top level
     * of one folder -- so a store of 2,748 notes answered as though all of them had been considered.
     */
    public static long embeddedNoteCount() {
        String sql = "SELECT count(DISTINCT file_path) FROM personal_chat_chunk "
                + "WHERE vector IS NOT NULL AND vector != '';";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Loads passage vectors WITHOUT their text.
     *
     * <p>A chunked corpus holds tens of thousands of passages; pulling their content along with
     * the vectors would drag tens of megabytes of text through memory on every retrieval, when
     * only the handful of winning passages is ever read. Content is fetched afterwards, by key.
     */
    public static List<ChatChunk> loadPersonalChatChunkVectors() throws SQLException, IOException {
        List<ChatChunk> out = new ArrayList<>();
        // The tier lives on the note, not the passage: one note is one provenance, and a column on
        // both would be two places to disagree. LEFT JOIN so a passage whose note row is missing is
        // still returned rather than silently dropped from retrieval.
        // typeof, because a row written before vectors were packed still holds JSON text and the
        // two cannot be told apart by their bytes: a packed vector may begin with any byte at all.
        String sql = "SELECT c.file_path, c.chunk_index, c.vector, typeof(c.vector) AS stored, m.tier "
                + "FROM personal_chat_chunk c LEFT JOIN personal_chat_memory m ON m.file_path = c.file_path "
                + "WHERE c.vector IS NOT NULL AND c.vector != '' AND c.embedding_model = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, com.osscli.Defaults.EMBEDDING_MODEL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new ChatChunk(
                            rs.getString("file_path"),
                            rs.getInt("chunk_index"),
                            "blob".equals(rs.getString("stored"))
                                    ? PackedVector.unpack(rs.getBytes("vector"))
                                    : MAPPER.readValue(rs.getString("vector"), double[].class),
                            Tier.of(rs.getString("tier"), Tier.KNOWLEDGE)));
                }
            }
        }
        return out;
    }

    /** How many passages are stored for a note. Zero means it predates chunking and needs indexing. */
    public static int countPersonalChatChunks(String filePath) throws SQLException {
        String sql = "SELECT COUNT(*) FROM personal_chat_chunk WHERE file_path = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, filePath);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public static String loadPersonalChatChunkContent(String filePath, int chunkIndex) throws SQLException {
        String sql = "SELECT content FROM personal_chat_chunk WHERE file_path = ? AND chunk_index = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, filePath);
            ps.setInt(2, chunkIndex);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("content") : null;
            }
        }
    }

    /** One stored passage, by where it is and what it says. */
    public record Passage(String filePath, int chunkIndex, String content) {}

    /**
     * Passages whose text holds these characters, at most {@code cap + 1} of them.
     *
     * <p>One more than the cap on purpose: the caller asked for a bound because a string found in
     * thousands of passages distinguishes none of them, and the extra row is how it tells "exactly
     * the cap" from "more than I was willing to read".
     */
    public static List<Passage> passagesContaining(String text, int cap) throws SQLException {
        List<Passage> out = new ArrayList<>();
        String sql = "SELECT file_path, chunk_index, content FROM personal_chat_chunk "
                + "WHERE instr(content, ?) > 0 LIMIT ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, text);
            ps.setInt(2, cap + 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Passage(rs.getString(1), rs.getInt(2), rs.getString(3)));
                }
            }
        }
        return out;
    }

    public static String loadPersonalChatFileName(String filePath) throws SQLException {
        String sql = "SELECT file_name FROM personal_chat_memory WHERE file_path = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, filePath);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("file_name") : null;
            }
        }
    }

    /** Plain row count for a table, or 0 if it does not exist. Used by `doctor`. */
    public static int countRows(String table) throws SQLException {
        try (Connection conn = DatabaseManager.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table + ";")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    /** Counts stored vectors grouped by the model that produced them. Null key = unknown. */
    public static java.util.Map<String, Integer> countVectorsByModel(String table) throws SQLException {
        java.util.Map<String, Integer> out = new java.util.LinkedHashMap<>();
        String sql = "SELECT COALESCE(embedding_model, '(unknown)') AS m, COUNT(*) AS n FROM " + table
                + " WHERE vector IS NOT NULL AND vector != '' GROUP BY m ORDER BY n DESC;";
        try (Connection conn = DatabaseManager.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                out.put(rs.getString("m"), rs.getInt("n"));
            }
        }
        return out;
    }

    public static String loadPersonalChatContent(String filePath) throws SQLException {
        String sql = "SELECT content FROM personal_chat_memory WHERE file_path = ?;";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, filePath);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("content");
                }
            }
        }
        return null;
    }

    private static String bytesToHex(byte[] hash) {
        StringBuilder hexString = new StringBuilder(2 * hash.length);
        for (byte b : hash) {
            String hex = Integer.toHexString(0xff & b);
            if (hex.length() == 1) hexString.append('0');
            hexString.append(hex);
        }
        return hexString.toString();
    }

    // ==========================================
    // 11. Personal Memory Retrieval Operations
    // ==========================================

    public static List<com.osscli.model.PrMemory> loadAllPersonalPrMemories() throws SQLException, IOException {
        String sql = "SELECT * FROM personal_pr_memory WHERE embedding_model = ?;";
        List<com.osscli.model.PrMemory> results = new ArrayList<>();
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, com.osscli.Defaults.EMBEDDING_MODEL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    double[] vector = MAPPER.readValue(rs.getString("vector"), double[].class);
                    results.add(new com.osscli.model.PrMemory(
                            rs.getString("repository"),
                            rs.getLong("pr_number"),
                            rs.getString("files_changed"),
                            rs.getString("generated_story"),
                            vector));
                }
            }
        }
        return results;
    }

    public static List<com.osscli.model.ChatMemory> loadAllPersonalChatMemories() throws SQLException, IOException {
        String sql = "SELECT file_name, content, vector FROM personal_chat_memory WHERE embedding_model = ?;";
        List<com.osscli.model.ChatMemory> results = new ArrayList<>();
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, com.osscli.Defaults.EMBEDDING_MODEL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    double[] vector = MAPPER.readValue(rs.getString("vector"), double[].class);
                    results.add(new com.osscli.model.ChatMemory(
                            rs.getString("file_name"), rs.getString("content"), vector));
                }
            }
        }
        return results;
    }

    public static Map<String, String> loadAllConfigs() throws SQLException {
        String sql = "SELECT key, value FROM system_config;";
        Map<String, String> configs = new HashMap<>();
        try (Connection conn = DatabaseManager.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                configs.put(rs.getString("key"), rs.getString("value"));
            }
        }
        return configs;
    }

    public static long savePromptHistory(
            long issueNumber,
            String repository,
            boolean ollamaAnswered,
            String escalationReason,
            String ollamaResponse,
            String promptText,
            int tokenEstimate,
            double confidenceScore,
            String providerSent)
            throws SQLException {
        String sql =
                "INSERT INTO prompt_history (issue_number, repository, ollama_answered, escalation_reason, ollama_response, prompt_text, token_estimate, confidence_score, provider_sent) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?);";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, issueNumber);
            ps.setString(2, repository);
            ps.setInt(3, ollamaAnswered ? 1 : 0);
            ps.setString(4, escalationReason);
            ps.setString(5, ollamaResponse);
            ps.setString(6, promptText);
            ps.setInt(7, tokenEstimate);
            ps.setDouble(8, confidenceScore);
            ps.setString(9, providerSent);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : -1;
            }
        }
    }

    public static void savePromptContextChunks(long promptId, List<com.osscli.model.PromptContextChunk> chunks)
            throws SQLException {
        String sql =
                "INSERT INTO prompt_context_chunks (prompt_id, source_type, source_ref, content, relevance_score, token_count, included) VALUES (?, ?, ?, ?, ?, ?, ?);";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            for (com.osscli.model.PromptContextChunk chunk : chunks) {
                ps.setLong(1, promptId);
                ps.setString(2, chunk.sourceType());
                ps.setString(3, chunk.sourceRef());
                ps.setString(4, chunk.content());
                ps.setDouble(5, chunk.relevanceScore());
                ps.setInt(6, chunk.tokenCount());
                ps.setInt(7, chunk.included() ? 1 : 0);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }
}
