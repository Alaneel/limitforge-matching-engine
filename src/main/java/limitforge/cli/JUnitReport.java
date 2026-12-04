package limitforge.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import limitforge.scenario.ScenarioRunner;

/** Writes scenario results in the JUnit XML format understood by CI systems. */
final class JUnitReport {
    private JUnitReport() {
    }

    static void write(Path file, List<ScenarioRunner.Result> results, List<String[]> parseErrors) {
        int failures = 0;
        for (ScenarioRunner.Result result : results) if (!result.passed()) failures++;
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        xml.append("<testsuite name=\"limitforge\" tests=\"").append(results.size() + parseErrors.size())
            .append("\" failures=\"").append(failures).append("\" errors=\"").append(parseErrors.size()).append("\">\n");
        for (ScenarioRunner.Result result : results) {
            String source = result.scenario().source() == null ? "" : result.scenario().source().toString();
            xml.append("  <testcase classname=\"").append(escape(source)).append("\" name=\"")
                .append(escape(result.scenario().name())).append("\" time=\"")
                .append(String.format("%.4f", result.nanos() / 1e9)).append("\"");
            if (result.passed()) {
                xml.append("/>\n");
                continue;
            }
            StringBuilder detail = new StringBuilder();
            if (result.error() != null) detail.append(result.error()).append('\n');
            for (ScenarioRunner.Failure failure : result.failures()) {
                detail.append(failure.headline()).append('\n');
                for (String line : failure.explanation()) detail.append("    ").append(line).append('\n');
            }
            String first = result.error() != null ? result.error() : result.failures().get(0).headline();
            xml.append(">\n    <failure message=\"").append(escape(first)).append("\">").append(escape(detail.toString()))
                .append("</failure>\n  </testcase>\n");
        }
        for (String[] error : parseErrors) {
            xml.append("  <testcase classname=\"").append(escape(error[0])).append("\" name=\"").append(escape(error[0]))
                .append("\">\n    <error message=\"").append(escape(error[1])).append("\"/>\n  </testcase>\n");
        }
        xml.append("</testsuite>\n");
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Files.writeString(file, xml);
        } catch (IOException e) {
            throw new IllegalStateException("cannot write " + file + ": " + e.getMessage(), e);
        }
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
