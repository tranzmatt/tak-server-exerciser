package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KeysFileTest {
    @TempDir
    Path dir;

    private final List<String> warnings = new ArrayList<>();
    private static final Set<String> WANTED = Set.of("TOMTOM_API_KEY", "FIRMS_MAP_KEY", "AISSTREAM_API_KEY");

    private Map<String, String> parse(String content) throws IOException {
        Path f = dir.resolve("keys");
        Files.writeString(f, content, StandardCharsets.UTF_8);
        return KeysFile.parse(f, WANTED, warnings::add);
    }

    @Test
    void readsPlainAndExportedAssignments() throws IOException {
        Map<String, String> m = parse("TOMTOM_API_KEY=abc123\nexport FIRMS_MAP_KEY=def456\n  AISSTREAM_API_KEY = x\n");
        assertEquals("abc123", m.get("TOMTOM_API_KEY"));
        assertEquals("def456", m.get("FIRMS_MAP_KEY"));
        assertFalse(m.containsKey("AISSTREAM_API_KEY"), "spaces around = are not an assignment, as in the Python tool");
    }

    @Test
    void quotesAreRemovedAndTextAfterTheClosingQuoteIsDropped() throws IOException {
        Map<String, String> m = parse("export TOMTOM_API_KEY=\"abc def\" # note\nFIRMS_MAP_KEY='single' trailing\n");
        assertEquals("abc def", m.get("TOMTOM_API_KEY"));
        assertEquals("single", m.get("FIRMS_MAP_KEY"));
    }

    @Test
    void anUnquotedTrailingCommentIsDropped() throws IOException {
        assertEquals("abc", parse("TOMTOM_API_KEY=abc   # my key\n").get("TOMTOM_API_KEY"));
        assertEquals("a#b", parse("TOMTOM_API_KEY=a#b\n").get("TOMTOM_API_KEY"));
    }

    @Test
    void namesNobodyAskedForAreNotReturned() throws IOException {
        Map<String, String> m = parse("SOME_OTHER_SECRET=nope\nTOMTOM_API_KEY=yes123\n");
        assertEquals(Map.of("TOMTOM_API_KEY", "yes123"), m);
    }

    @Test
    void emptyValuesAreSkippedAndTheLastAssignmentWins() throws IOException {
        Map<String, String> m = parse("TOMTOM_API_KEY=\nFIRMS_MAP_KEY=first1\nFIRMS_MAP_KEY=second2\n");
        assertEquals(Map.of("FIRMS_MAP_KEY", "second2"), m);
    }

    @Test
    void shellExpansionIsNeverExecutedAndTheWarningNamesTheVariableNotTheValue() throws IOException {
        Map<String, String> m = parse("TOMTOM_API_KEY=$(cat /etc/passwd)\nFIRMS_MAP_KEY=`id`\nAISSTREAM_API_KEY=${HOME}secret\n");
        assertEquals(Map.of(), m);
        assertEquals(3, warnings.size());
        assertTrue(warnings.get(0).contains("TOMTOM_API_KEY"));
        assertTrue(warnings.stream().noneMatch(w -> w.contains("passwd") || w.contains("secret")), warnings.toString());
    }

    @Test
    void expansionInTheMiddleOfAValueIsAlsoRefused() throws IOException {
        assertEquals(Map.of(), parse("TOMTOM_API_KEY=abc$(id)\nFIRMS_MAP_KEY=abc`id`\nAISSTREAM_API_KEY=abc${HOME}\n"));
        assertEquals(3, warnings.size());
    }

    @Test
    void aValueStartingWithADollarIsIgnored() throws IOException {
        assertEquals(Map.of(), parse("TOMTOM_API_KEY=$OTHER\n"));
        assertEquals(1, warnings.size());
    }

    @Test
    void anUnterminatedQuoteIsIgnoredWithAWarningThatDoesNotEchoIt() throws IOException {
        assertEquals(Map.of(), parse("TOMTOM_API_KEY=\"abc123\n"));
        assertEquals(1, warnings.size());
        assertFalse(warnings.get(0).contains("abc123"));
    }

    @Test
    void aMissingFileGivesNothingAndOneWarning() {
        Map<String, String> m = KeysFile.parse(dir.resolve("nope"), WANTED, warnings::add);
        assertEquals(Map.of(), m);
        assertEquals(1, warnings.size());
    }

    @Test
    void aTildeMeansTheHomeFolder() {
        String home = System.getProperty("user.home");
        assertEquals(Path.of(home, ".bashrc.keys"), KeysFile.expand("~/.bashrc.keys"));
        assertEquals(Path.of(home), KeysFile.expand("~"));
        assertEquals(Path.of("/etc/keys"), KeysFile.expand("/etc/keys"));
        assertEquals(Path.of("rel/keys"), KeysFile.expand("rel/keys"));
    }
}
