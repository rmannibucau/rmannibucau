import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import static java.util.stream.Collectors.joining;

// Integration tests: java .github/scripts/UpdateProfileTest.java
// Exercises the source launcher with a fake gh executable; no network or token needed.
public class UpdateProfileTest {
    private static final String START = "<!-- github-activity:start -->";
    private static final String END = "<!-- github-activity:end -->";

    public static void main(final String[] args) throws Exception {
        final var script = Path.of(".github/scripts/UpdateProfile.java").toAbsolutePath();
        final var directory = Files.createTempDirectory("profile-test-");
        try {
            final var gh = directory.resolve("gh");
            Files.writeString(gh, """
                    #!/bin/sh
                    case " $* " in
                      *" --paginate "*) ;;
                      *) exit 9 ;;
                    esac
                    trace() {
                      if [ "$TRACE_GH" = "yes" ]; then
                        while ! mkdir "$FIXTURES/trace-lock" 2>/dev/null; do
                          sleep 0.01
                        done
                        printf '%s\t%s\t%s\n' "$(date +%s%N)" "$1" "$endpoint" >> "$FIXTURES/trace"
                        rmdir "$FIXTURES/trace-lock"
                      fi
                    }
                    endpoint="$4"
                    trace start
                    trap 'trace end' 0
                    case "$endpoint" in
                      repos/*/languages)
                        if [ "$TRACE_GH" = "yes" ]; then
                          sleep 2
                        fi
                        if [ "$FAIL_API" = "language" ] && [ "$endpoint" = "repos/rmannibucau/one/languages" ]; then
                          exit 1
                        fi ;;
                    esac
                    case "$4" in
                      users/rmannibucau) cat "$FIXTURES/profile" ;;
                      users/rmannibucau/repos*) cat "$FIXTURES/repos" ;;
                      users/rmannibucau/events/public*)
                        if [ "$FAIL_API" = "events" ]; then
                          exit 1
                        fi
                        cat "$FIXTURES/events" ;;
                      repos/rmannibucau/one/languages) printf 'Java\t1000\n' ;;
                      repos/rmannibucau/two/languages) printf 'Java\t800\nC|[x]<&"\t200\n' ;;
                      repos/rmannibucau/three/languages) ;;
                      repos/rmannibucau/no-language/languages) ;;
                      repos/rmannibucau/four/languages) ;;
                      repos/rmannibucau/five/languages) ;;
                      *) exit 8 ;;
                    esac
                    """);
            if (!gh.toFile().setExecutable(true)) {
                throw new IOException("Cannot make fixture executable");
            }
            Files.writeString(directory.resolve("profile"), "42\t2010-01-02T00:00:00Z\t7\n");
            Files.writeString(directory.resolve("repos"), """
                    rmannibucau/one	false	false	5	2	Java
                    rmannibucau/two	false	false	7	3	Java
                    rmannibucau/three	false	false	0	0	C|[x]<&"
                    rmannibucau/no-language	false	false	0	0\t
                    rmannibucau/four	false	false	0	0\t
                    rmannibucau/five	false	false	0	0\t
                    rmannibucau/fork	false	true	999	999	Python
                    rmannibucau/private	true	false	999	999	Secret
                    """);
            Files.writeString(directory.resolve("events"), """
                    2026-01-03T00:00:00Z	WatchEvent	org/ignored	started\t
                    2026-01-03T00:00:00Z	PullRequestEvent	org/my_repo	opened	https://github.com/org/my_repo/pull/12
                    2026-01-02T00:00:00Z	PullRequestEvent	org/my_repo	closed	https://github.com/org/my_repo/pull/11
                    2026-01-01T00:00:00Z	PushEvent	org/code	\t
                    """);
            final var readme = directory.resolve("README.md");
            final var original = "Keep this introduction.\n\n" + START + "\nstale\n" + END + "\nKeep this footer.\n";
            Files.writeString(readme, original);
            run(script, directory, readme, "none", true, true);
            verifyTrace(directory.resolve("trace"));
            final var updated = Files.readString(readme);
            check(updated.startsWith("Keep this introduction.\n\n" + START), "Introduction preserved");
            check(updated.endsWith(END + "\nKeep this footer.\n"), "Footer preserved");
            verifyReadmeImages(updated);
            final var profileSvg = directory.resolve("github-profile.svg");
            final var activitySvg = directory.resolve("github-activity.svg");
            final var profile = readSvg(profileSvg);
            final var profileText = profile.getDocumentElement().getTextContent();
            final var profileTextNodes = profile.getElementsByTagNameNS("http://www.w3.org/2000/svg", "text");
            final var profileValues = new HashSet<String>();
            for (int i = 0; i < profileTextNodes.getLength(); i++) {
                profileValues.add(profileTextNodes.item(i).getTextContent());
            }
            for (final var value : new String[]{"42", "7", "6", "12", "5", "Java", "90.0%", "10.0%", "C|[x]<&\""}) {
                check(profileValues.contains(value), "Profile SVG includes exact public data text: " + value);
            }
            check(!profileText.contains("Secret") && !profileText.contains("Python") && !profileText.contains("999"),
                    "Profile SVG excludes private and fork data");
            final var activity = readSvg(activitySvg);
            final var activityText = activity.getDocumentElement().getTextContent();
            check(activityText.contains("org/my_repo") && activityText.contains("org/code"), "Activity SVG includes selected repositories");
            check(activityText.contains("2026-01-03") && !activityText.contains("2026-01-02"), "Activity SVG selects latest repository event");
            check(activityText.indexOf("org/my_repo") < activityText.indexOf("org/code"), "Activity SVG newest first");
            check(activityText.contains("Selected events, not a contribution total."), "Activity SVG explains feed scope");
            final var activityXml = Files.readString(activitySvg);
            for (final var excluded : new String[]{"ignored", "pull/11", "private", "failure", "Secret"}) {
                check(!activityXml.contains(excluded), "Activity SVG excludes " + excluded);
            }
            final var initialProfileSvg = Files.readAllBytes(profileSvg);
            final var initialActivitySvg = Files.readAllBytes(activitySvg);
            run(script, directory, readme, "none", false, true);
            check(updated.equals(Files.readString(readme)), "Idempotent generation on the same UTC day");
            verifyUnchangedSvgs(directory, initialProfileSvg, initialActivitySvg);

            run(script, directory, readme, "events", false, false);
            check(updated.equals(Files.readString(readme)), "API failure leaves README untouched");
            verifyUnchangedSvgs(directory, initialProfileSvg, initialActivitySvg);
            run(script, directory, readme, "language", false, false);
            check(updated.equals(Files.readString(readme)), "Language API failure leaves README untouched");
            verifyUnchangedSvgs(directory, initialProfileSvg, initialActivitySvg);
            Files.writeString(directory.resolve("repos"), "rmannibucau/partial\tfalse\tfalse\t0\t0\n");
            run(script, directory, readme, "none", false, false);
            check(updated.equals(Files.readString(readme)), "Incomplete repository list leaves README untouched");
            verifyUnchangedSvgs(directory, initialProfileSvg, initialActivitySvg);
            Files.writeString(directory.resolve("repos"), "");
            Files.writeString(directory.resolve("profile"), "42\t2010-01-02T00:00:00Z\t0\n");
            Files.writeString(directory.resolve("events"), "");
            run(script, directory, readme, "none", false, true);
            verifyReadmeImages(Files.readString(readme));
            final var emptyProfile = readSvg(profileSvg).getDocumentElement().getTextContent();
            final var emptyActivity = readSvg(activitySvg).getDocumentElement().getTextContent();
            check(emptyProfile.toLowerCase(Locale.ROOT).contains("no language"), "SVG explains empty language data");
            check(emptyActivity.toLowerCase(Locale.ROOT).contains("no matching activity"), "SVG explains empty activity data");
            check(!emptyProfile.contains("NaN") && !emptyProfile.contains("Infinity") && !emptyProfile.contains("Java"),
                    "Empty profile SVG has no invalid percentages or stale languages");
            check(!emptyActivity.contains("org/my_repo") && !emptyActivity.contains("org/code"), "Empty activity SVG has no stale events");

            final var manyEvents = new StringBuilder();
            for (int day = 1; day <= 12; day++) {
                manyEvents.append("2026-01-%02dT00:00:00Z\tPushEvent\torg/repo%d\t\t\n".formatted(day, day));
            }
            Files.writeString(directory.resolve("events"), manyEvents);
            run(script, directory, readme, "none", false, true);
            final var limited = Files.readString(readme);
            verifyReadmeImages(limited);
            final var selectedSvgText = readSvg(activitySvg).getDocumentElement().getTextContent();
            check(Pattern.compile("org/repo[0-9]+").matcher(selectedSvgText).results().count() == 6, "Six selected SVG activities");
            int previousPosition = -1;
            for (int day = 12; day >= 7; day--) {
                final var position = selectedSvgText.indexOf("2026-01-%02d".formatted(day));
                check(position > previousPosition, "Six newest SVG activities in descending order: " + day);
                check(selectedSvgText.contains("org/repo" + day), "SVG activity repository: " + day);
                previousPosition = position;
            }
            for (int day = 1; day <= 6; day++) {
                check(!selectedSvgText.contains("2026-01-%02d".formatted(day)), "Older activity omitted from SVG: " + day);
            }
            final var limitedProfileSvg = Files.readAllBytes(profileSvg);
            final var limitedActivitySvg = Files.readAllBytes(activitySvg);

            Files.writeString(directory.resolve("events"), "2026-01-01T00:00:00Z\tIssuesEvent\torg/repo\topened\tfile:///tmp/secret\n");
            run(script, directory, readme, "none", false, false);
            check(limited.equals(Files.readString(readme)), "Invalid URL leaves README untouched");
            verifyUnchangedSvgs(directory, limitedProfileSvg, limitedActivitySvg);

            for (final var invalid : new String[]{"No markers", END + START, START + START + END, START + END + END}) {
                Files.writeString(readme, invalid);
                run(script, directory, readme, "none", false, false);
                check(invalid.equals(Files.readString(readme)), "Invalid markers leave README untouched");
                verifyUnchangedSvgs(directory, limitedProfileSvg, limitedActivitySvg);
            }
            System.out.println("All profile generator integration tests passed.");
        } finally {
            try (final var files = Files.walk(directory)) {
                for (final var file : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private static void verifyReadmeImages(final String readme) {
        final var start = readme.indexOf(START);
        final var end = readme.indexOf(END);
        check(start >= 0 && end > start, "README has marked footer");
        final var footer = readme.substring(start + START.length(), end);
        check(Pattern.compile("!\\[[^\\]\\r\\n]+\\]\\(github-profile\\.svg\\)").matcher(footer).find(), "README embeds profile SVG");
        check(footer.contains("![Selected recent public GitHub activity](github-activity.svg)"), "README embeds activity SVG with accurate alt text");
        check(!footer.contains("<details") && !footer.contains("<summary"), "No expandable section in marked footer");
        check(!footer.toLowerCase(Locale.ROOT).contains("statistics, activity links and methodology"), "No statistics heading in marked footer");
        check(!Pattern.compile("(?m)^\\s*\\|.*\\|\\s*$").matcher(footer).find(), "No Markdown table in marked footer");
        check(Pattern.compile("\\s*!\\[[^\\]\\r\\n]+\\]\\(github-profile\\.svg\\)\\s+" +
                "!\\[Selected recent public GitHub activity\\]\\(github-activity\\.svg\\)\\s*").matcher(footer).matches(),
                "Marked footer contains only the two image references");
    }

    private static Document readSvg(final Path path) throws Exception {
        final var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        final Document document;
        try (final var input = Files.newInputStream(path)) {
            document = factory.newDocumentBuilder().parse(input);
        }
        final var namespace = "http://www.w3.org/2000/svg";
        final var root = document.getDocumentElement();
        check("svg".equals(root.getLocalName()) && namespace.equals(root.getNamespaceURI()), "Namespaced SVG root: " + path);
        check("400".equals(root.getAttribute("width")), "SVG width is 400: " + path);
        for (final var name : new String[]{"title", "desc"}) {
            final var nodes = root.getElementsByTagNameNS(namespace, name);
            check(nodes.getLength() > 0 && !nodes.item(0).getTextContent().isBlank(), "Nonempty SVG " + name + ": " + path);
        }
        final var elements = document.getElementsByTagName("*");
        final var allowed = Set.of("svg", "title", "desc", "style", "defs", "linearGradient", "radialGradient", "stop",
                "clipPath", "mask", "g", "rect", "text", "tspan", "path", "line", "circle", "ellipse", "polygon", "polyline", "a", "image", "use", "symbol");
        for (int i = 0; i < elements.getLength(); i++) {
            final var element = (Element) elements.item(i);
            check(namespace.equals(element.getNamespaceURI()) && allowed.contains(element.getLocalName()),
                    "No injected or active elements in SVG: " + element.getTagName());
            final var attributes = element.getAttributes();
            for (int j = 0; j < attributes.getLength(); j++) {
                final var attribute = attributes.item(j);
                check(!attribute.getNodeName().toLowerCase(Locale.ROOT).startsWith("on"), "No SVG event handlers");
                if (Set.of("image", "use").contains(element.getLocalName()) && "href".equals(attribute.getLocalName())) {
                    check(attribute.getNodeValue().startsWith("#"), "No external SVG resource references");
                }
            }
        }
        return document;
    }

    private static void verifyUnchangedSvgs(final Path directory, final byte[] profile, final byte[] activity) throws IOException {
        check(Arrays.equals(profile, Files.readAllBytes(directory.resolve("github-profile.svg"))), "Profile SVG unchanged");
        check(Arrays.equals(activity, Files.readAllBytes(directory.resolve("github-activity.svg"))), "Activity SVG unchanged");
    }

    private static void verifyTrace(final Path trace) throws IOException {
        final var started = new HashSet<String>();
        final var ended = new HashSet<String>();
        final var activeLanguages = new HashSet<String>();
        long previousStart = 0;
        int maximumActive = 0;
        for (final var line : Files.readAllLines(trace)) {
            final var fields = line.split("\t", -1);
            check(fields.length == 3, "Valid fake-gh trace record: " + line);
            final var timestamp = Long.parseLong(fields[0]);
            final var endpoint = fields[2];
            final var language = endpoint.endsWith("/languages");
            if ("start".equals(fields[1])) {
                check(started.add(endpoint), "CLI endpoint invoked once: " + endpoint);
                if (previousStart != 0) {
                    final var spacing = timestamp - previousStart;
                    check(spacing >= TimeUnit.MILLISECONDS.toNanos(200),
                            "CLI starts spaced by at least 200 ms, observed " + spacing + " ns before " + endpoint);
                }
                previousStart = timestamp;
                if (language) {
                    activeLanguages.add(endpoint);
                    maximumActive = Math.max(maximumActive, activeLanguages.size());
                    check(activeLanguages.size() <= 4, "At most four active language CLI calls");
                }
            } else {
                check("end".equals(fields[1]), "Known trace event: " + line);
                check(started.contains(endpoint) && ended.add(endpoint), "CLI call ends once after starting: " + endpoint);
                if (language) {
                    check(activeLanguages.remove(endpoint), "Language call was active: " + endpoint);
                }
            }
        }
        check(started.equals(Set.of("users/rmannibucau", "users/rmannibucau/repos?type=owner&per_page=100",
                "users/rmannibucau/events/public?per_page=100", "repos/rmannibucau/one/languages",
                "repos/rmannibucau/two/languages", "repos/rmannibucau/three/languages",
                "repos/rmannibucau/no-language/languages", "repos/rmannibucau/four/languages",
                "repos/rmannibucau/five/languages")), "All expected CLI calls traced, including six language calls");
        check(ended.equals(started) && activeLanguages.isEmpty(), "All traced CLI calls completed");
        check(maximumActive > 1, "Language CLI calls overlap; observed maximum " + maximumActive);
    }

    private static void run(final Path script, final Path directory, final Path readme,
                            final String failure, final boolean trace, final boolean success) throws Exception {
        final var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                script.toString(), readme.toString()).redirectErrorStream(true);
        builder.environment().put("PATH", directory + ":" + System.getenv("PATH"));
        builder.environment().put("FIXTURES", directory.toString());
        builder.environment().put("FAIL_API", failure);
        builder.environment().put("TRACE_GH", trace ? "yes" : "no");
        final var process = builder.start();
        final String output;
        try (final var reader = process.inputReader()) {
            output = reader.lines().collect(joining("\n"));
        }
        final var exit = process.waitFor();
        if ((exit == 0) != success) {
            throw new AssertionError("Unexpected exit code " + exit + ": " + output);
        }
    }

    private static void check(final boolean condition, final String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
