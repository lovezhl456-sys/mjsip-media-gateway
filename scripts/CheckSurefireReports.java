import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;

class CheckSurefireReports {
    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[0]);
        if (!Files.isDirectory(directory)) {
            throw new IllegalStateException("No Surefire XML reports in " + directory);
        }

        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var parser = factory.newDocumentBuilder();

        long tests = 0;
        try (var reports = Files.newDirectoryStream(directory, "TEST-*.xml")) {
            for (Path report : reports) {
                Element suite = parser.parse(report.toFile()).getDocumentElement();
                if (!"testsuite".equals(suite.getTagName())) {
                    throw new IllegalStateException("Invalid Surefire report: " + report);
                }
                tests += count(suite, "tests");
                long failures = count(suite, "failures");
                long errors = count(suite, "errors");
                long skipped = count(suite, "skipped");
                if (failures != 0 || errors != 0 || skipped != 0) {
                    throw new IllegalStateException(report.getFileName() + ": failures=" + failures
                            + ", errors=" + errors + ", skipped=" + skipped);
                }
            }
        }
        if (tests == 0) {
            throw new IllegalStateException("No tests ran. Expected fresh Surefire XML reports in " + directory);
        }
        System.out.println("Verified " + tests + " tests with zero failures, errors, or skips.");
    }

    private static long count(Element suite, String attribute) {
        long count = Long.parseLong(suite.getAttribute(attribute));
        if (count < 0) {
            throw new IllegalStateException("Negative Surefire count: " + attribute);
        }
        return count;
    }
}
