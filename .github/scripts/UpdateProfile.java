import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

// Java 25 source launcher: java .github/scripts/UpdateProfile.java README.md
// Uses the runner's GitHub CLI for authentication, pagination and JSON extraction.
public class UpdateProfile {
    private static final String USER = "rmannibucau";
    private static final String START = "<!-- github-activity:start -->";
    private static final String END = "<!-- github-activity:end -->";
    private static final Lock REQUEST_LOCK = new ReentrantLock();
    private static long nextRequest;

    public static void main(final String[] args) throws Exception {
        if (Runtime.version().feature() < 25) {
            throw new IllegalStateException("Java 25 or newer is required");
        }
        if (args.length != 1) {
            throw new IllegalArgumentException("Usage: java UpdateProfile.java <README.md>");
        }
        final var path = Path.of(args[0]).toAbsolutePath();
        final var original = Files.readString(path);
        final var start = original.indexOf(START);
        final var end = original.indexOf(END);
        if (start < 0 || end < start || start != original.lastIndexOf(START) || end != original.lastIndexOf(END)) {
            throw new IllegalArgumentException("README must contain exactly one ordered pair of activity markers");
        }
        final var profile = api("users/" + USER, "[.followers, .created_at, .public_repos] | @tsv").getFirst();
        final var repositories = api("users/" + USER + "/repos?type=owner&per_page=100",
                ".[] | [.full_name, .private, .fork, .stargazers_count, .forks_count] | @tsv");
        final var publicCount = repositories.stream().filter(repository -> !Boolean.parseBoolean(repository[1])).count();
        if (publicCount != Long.parseLong(profile[2])) {
            throw new IOException("Incomplete or changing public repository list; refusing to publish partial statistics. Retry the workflow.");
        }
        final var events = api("users/" + USER + "/events/public?per_page=100", """
                .[] | select(.public == true) |
                [.created_at, .type, .repo.name, (.payload.action // ""),
                 (.payload.pull_request.html_url // .payload.issue.html_url // .payload.release.html_url //
                  (if .type == "PullRequestEvent" and (.payload.number // .payload.pull_request.number) != null
                   then "https://github.com/" + .repo.name + "/pull/" + ((.payload.number // .payload.pull_request.number) | tostring)
                   else "" end))] | @tsv
                """);
        final var rendered = render(profile, repositories, events);
        final var replacement = original.substring(0, start + START.length()) + "\n\n" +
                rendered.markdown() + "\n" + original.substring(end);
        // Fetch and render everything before touching any published file.
        write(path.resolveSibling("github-profile.svg"), rendered.profileSvg());
        write(path.resolveSibling("github-activity.svg"), rendered.activitySvg());
        write(path, replacement);
    }

    private static void write(final Path path, final String content) throws IOException {
        if (!Files.exists(path) || !Files.readString(path).equals(content)) {
            final var temporary = Files.createTempFile(path.getParent(), ".profile-", ".tmp");
            try {
                Files.writeString(temporary, content);
                Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }

    private static List<String[]> api(final String endpoint, final String query) throws Exception {
        // Space CLI invocations by at least 250 ms, shared by all workers.
        REQUEST_LOCK.lockInterruptibly();
        try {
            final var delay = nextRequest - System.nanoTime();
            if (delay > 0) {
                TimeUnit.NANOSECONDS.sleep(delay);
            }
            nextRequest = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250);
        } finally {
            REQUEST_LOCK.unlock();
        }
        final var process = new ProcessBuilder("gh", "api", "--hostname", "github.com", endpoint,
                "--paginate", "--jq", query, "-H", "Accept: application/vnd.github+json",
                "-H", "X-GitHub-Api-Version: 2022-11-28")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                final var output = executor.submit(() -> {
                    try (final var reader = process.inputReader()) {
                        return reader.lines().map(line -> line.split("\t", -1)).toList();
                    }
                });
                if (!process.waitFor(2, TimeUnit.MINUTES)) {
                    throw new IOException("GitHub API request timed out: " + endpoint);
                }
                if (process.exitValue() != 0) {
                    throw new IOException("GitHub API request failed: " + endpoint);
                }
                return output.get();
            } finally {
                // Kill before closing the reader executor, including when a sibling task cancels us.
                process.destroyForcibly();
            }
        }
    }

    private static Rendered render(final String[] profile, final List<String[]> repositories, final List<String[]> events) throws Exception {
        final var originals = repositories.stream()
                .filter(repository -> !Boolean.parseBoolean(repository[1]) && !Boolean.parseBoolean(repository[2])).toList();
        final var stars = originals.stream().mapToLong(repository -> Long.parseLong(repository[3])).sum();
        final var forks = originals.stream().mapToLong(repository -> Long.parseLong(repository[4])).sum();
        final var languages = languages(originals);
        final var markdown = """
                ![Public GitHub profile: repositories, stars, forks, followers and language distribution](github-profile.svg)
                ![Selected recent public GitHub activity](github-activity.svg)
                """;
        final var recent = new ArrayList<Activity>();
        final var seen = new HashSet<String>();
        for (final var event : events.stream().sorted(Comparator.comparing((String[] event) -> event[0]).reversed()).toList()) {
            final var label = switch (event[1]) {
                case "PushEvent" -> "Pushed code to";
                case "PullRequestEvent" -> "Pull request " + event[3] + " in";
                case "IssuesEvent" -> "Issue " + event[3] + " in";
                case "ReleaseEvent" -> "Release " + event[3] + " in";
                default -> null;
            };
            if (label == null || !seen.add(event[1] + ":" + event[2])) {
                continue;
            }
            final var url = event[4].isBlank() ? "https://github.com/" + event[2] : event[4];
            if (!url.startsWith("https://github.com/")) {
                throw new IllegalArgumentException("Unexpected activity URL");
            }
            recent.add(new Activity(LocalDate.parse(event[0].substring(0, 10)).toString(), label, event[2], url));
            if (recent.size() == 8) {
                break;
            }
        }
        return new Rendered(markdown, profileSvg(profile, originals.size(), stars, forks, languages), activitySvg(recent));
    }

    private record Activity(String date, String label, String repository, String url) {}

    private record Rendered(String markdown, String profileSvg, String activitySvg) {}

    private static String profileSvg(final String[] profile, final int originals, final long stars, final long forks,
                                     final Map<String, Long> languages) {
        final var svg = canvas("Public profile", "Repository statistics and language bytes for owned public repositories, excluding forks.");
        text(svg, 16, 57, "muted small", "@" + USER + " / joined " + profile[1].substring(0, 4));
        metric(svg, 90, profile[2], "Public repositories (including forks)");
        metric(svg, 120, Integer.toString(originals), "Original public repositories");
        metric(svg, 150, Long.toString(stars), "Stars on original repositories");
        metric(svg, 180, Long.toString(forks), "Forks of original repositories");
        metric(svg, 210, profile[0], "Followers");
        svg.append("<path d=\"M16 231H384\" class=\"divider\"/>\n");
        text(svg, 16, 257, "section", "Languages");
        text(svg, 16, 277, "muted small", "Code bytes across original public repositories");
        final var total = languages.values().stream().mapToLong(Long::longValue).sum();
        if (total == 0) {
            text(svg, 16, 321, "muted", "No language data available.");
        } else {
            final var ranked = languages.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder()).thenComparing(Map.Entry.comparingByKey()))
                    .limit(8).toList();
            svg.append("<defs><clipPath id=\"bar\"><rect x=\"16\" y=\"293\" width=\"368\" height=\"8\" rx=\"4\"/></clipPath></defs>\n")
                    .append("<rect x=\"16\" y=\"293\" width=\"368\" height=\"8\" rx=\"4\" fill=\"#8b949e\"/>\n<g clip-path=\"url(#bar)\">\n");
            double x = 16;
            for (int i = 0; i < ranked.size(); i++) {
                final var entry = ranked.get(i);
                final var width = 368.0 * entry.getValue() / total;
                svg.append(String.format(Locale.ROOT, "<rect x=\"%.3f\" y=\"293\" width=\"%.3f\" height=\"8\" fill=\"%s\"/>\n", x, width, color(entry.getKey(), i)));
                x += width;
            }
            svg.append("</g>\n");
            for (int i = 0; i < ranked.size(); i++) {
                final var entry = ranked.get(i);
                final var left = 16 + (i % 2) * 192;
                final var top = 329 + (i / 2) * 27;
                svg.append("<circle cx=\"").append(left + 4).append("\" cy=\"").append(top - 5)
                        .append("\" r=\"4\" fill=\"").append(color(entry.getKey(), i)).append("\"/>\n");
                text(svg, left + 15, top, "small", shorten(entry.getKey(), 12));
                text(svg, left + 176, top, "muted small end", String.format(Locale.ROOT, "%.1f%%", 100.0 * entry.getValue() / total));
            }
            final var other = total - ranked.stream().mapToLong(Map.Entry::getValue).sum();
            if (other > 0) {
                text(svg, 16, 438, "muted small", String.format(Locale.ROOT, "Other languages: %.1f%%", 100.0 * other / total));
            }
        }
        text(svg, 16, 459, "muted small", "Repository statistics, not a skills ranking.");
        return finish(svg);
    }

    private static String activitySvg(final List<Activity> recent) {
        final var svg = canvas("Recent public activity", "Selected public activity, not a complete contribution history.");
        text(svg, 16, 57, "muted small", "Across personal and organization repositories");
        if (recent.isEmpty()) {
            text(svg, 16, 99, "muted", "No matching activity in the public feed.");
        } else {
            final var selected = recent.stream().limit(6).toList();
            svg.append("<path d=\"M24 88V").append(88 + (selected.size() - 1) * 57).append("\" class=\"timeline\"/>\n");
            for (int i = 0; i < selected.size(); i++) {
                final var activity = selected.get(i);
                final var y = 88 + i * 57;
                svg.append("<circle cx=\"24\" cy=\"").append(y).append("\" r=\"6\" class=\"dot\"/>\n");
                text(svg, 43, y + 4, "muted small", activity.date());
                text(svg, 43, y + 23, "event", shorten(activity.repository(), 35));
                text(svg, 43, y + 40, "muted small", activity.label());
            }
        }
        text(svg, 16, 459, "muted small", "Selected events, not a contribution total.");
        return finish(svg);
    }

    private static StringBuilder canvas(final String title, final String description) {
        final var svg = new StringBuilder("""
                <svg xmlns="http://www.w3.org/2000/svg" width="400" height="500" viewBox="0 0 400 500" role="img" aria-labelledby="title description">
                """).append("<title id=\"title\">").append(xml(title)).append("</title>\n<desc id=\"description\">").append(xml(description)).append("</desc>\n")
                .append("""
                <style>
                  text{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;fill:#1f2328;font-size:14px}
                  .muted{fill:#59636e}.small{font-size:12px}.end{text-anchor:end}
                  .heading{font-size:16px;font-weight:600}.number,.section{font-weight:600}
                  .event{fill:#0969da;font-size:14px;font-weight:600}
                  .divider,.timeline{stroke:#d1d9e0;stroke-width:1;fill:none}
                  .timeline{stroke-width:2}.dot{fill:#f6f8fa;stroke:#9198a1;stroke-width:1.5}
                  @media(prefers-color-scheme:dark){
                    text{fill:#f0f6fc}.muted{fill:#9198a1}.event{fill:#4493f8}
                    .divider,.timeline{stroke:#3d444d}.dot{fill:#151b23;stroke:#9198a1}
                  }
                </style>
                <path d="M16 39H384" class="divider"/>
                """);
        text(svg, 16, 24, "heading", title);
        return svg;
    }

    private static void metric(final StringBuilder svg, final int y, final String value, final String label) {
        text(svg, 16, y, "muted", label);
        text(svg, 384, y, "number end", String.format(Locale.US, "%,d", Long.parseLong(value)));
    }

    private static String finish(final StringBuilder svg) {
        text(svg, 16, 485, "muted small", "Public REST data / " + LocalDate.now(ZoneOffset.UTC) + " UTC");
        return svg.append("</svg>\n").toString();
    }

    private static void text(final StringBuilder svg, final int x, final int y, final String style, final String value) {
        svg.append("<text x=\"").append(x).append("\" y=\"").append(y).append("\" class=\"").append(style)
                .append("\">").append(xml(value)).append("</text>\n");
    }

    private static String xml(final String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static String shorten(final String value, final int length) {
        return value.length() > length ? value.substring(0, length - 3) + "..." : value;
    }

    private static String color(final String language, final int index) {
        return switch (language) {
            case "HTML" -> "#e34c26";
            case "Java" -> "#b07219";
            case "JavaScript" -> "#f1e05a";
            case "C#" -> "#9b4fda";
            case "CSS" -> "#8b6ccc";
            case "TypeScript" -> "#3178c6";
            case "SCSS" -> "#c6538c";
            case "Groovy" -> "#4298b8";
            default -> List.of("#14b8a6", "#818cf8", "#fb923c", "#38bdf8").get(index % 4);
        };
    }

    private static Map<String, Long> languages(final List<String[]> repositories) throws Exception {
        final Map<String, Long> result = new LinkedHashMap<>();
        try (final var executor = Executors.newFixedThreadPool(4, Thread.ofVirtual().factory())) {
            final var tasks = repositories.stream()
                    .map(repository -> executor.submit(() -> api("repos/" + repository[0] + "/languages",
                            "to_entries[] | [.key, .value] | @tsv"))).toList();
            try {
                for (final var task : tasks) {
                    for (final var language : task.get()) {
                        result.merge(language[0], Long.parseLong(language[1]), Long::sum);
                    }
                }
            } finally {
                tasks.forEach(task -> task.cancel(true));
            }
        }
        return result;
    }
}
