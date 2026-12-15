package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class FirmsFeedTest {
    /** Same placeholder the golden generator puts in the environment (tools/gen_golden_feeds.py). */
    static final String KEY = "golden-" + "firms-key";
    private static final KeyLookup HAS_KEY = name -> Optional.of(KEY);
    private static final String HEADER = "latitude,longitude,bright_ti4,acq_date,acq_time,satellite,confidence,frp,daynight\n";

    private static FirmsFeed feed(HttpSource http) {
        return new FirmsFeed(http, FeedOptions.defaultsFor("firms"), HAS_KEY);
    }

    private static List<String> xml(List<CotEvent> events) {
        return events.stream().map(e -> GoldenSupport.oneLine(e.toXml(GoldenSupport.NOW))).toList();
    }

    private static String row(String lat, String frp, String conf) {
        return lat + ",-82.4,340.0,2026-01-01,0545,N," + conf + "," + frp + ",N\n";
    }

    @Test
    void eventsMatchPythonGolden() throws Exception {
        FakeHttp http = new FakeHttp(GoldenSupport.fixture("firms.csv"));
        assertEquals(GoldenSupport.goldenLines("firms.xml"), xml(feed(http).fetch(List.of(AdsbFeedTest.AREA))));
    }

    @Test
    void requestsMatchPythonGolden() throws Exception {
        FakeHttp http = new FakeHttp(GoldenSupport.fixture("firms.csv"));
        feed(http).fetch(List.of(AdsbFeedTest.AREA));
        assertEquals(GoldenSupport.goldenLines("firms.requests.txt"), http.requests);
    }

    @Test
    void theBlockerNamesTheMissingKeyAndClearsWhenItIsFound() {
        HttpSource none = (url, params) -> "";
        assertEquals(Optional.of("needs a FIRMS key"),
                new FirmsFeed(none, FeedOptions.defaultsFor("firms"), name -> Optional.empty()).blocker());
        assertEquals(Optional.empty(), feed(none).blocker());
    }

    @Test
    void theSameFireSeenBothSourcesIsOneEvent() throws Exception {
        FakeHttp http = new FakeHttp(GoldenSupport.fixture("firms.csv"));
        assertEquals(4, feed(http).fetch(List.of(AdsbFeedTest.AREA)).size(), "six rows, one dropped as low, one unreadable");
        assertEquals(2, http.requests.size(), "one request per source");
    }

    @Test
    void strongestFiresComeFirstAndEqualOnesKeepTheirOrder() throws Exception {
        String csv = HEADER + row("27.10", "5.0", "n") + row("27.20", "40.0", "n") + row("27.30", "5.0", "n") + row("27.40", "60.0", "n");
        List<CotEvent> out = feed(new FakeHttp(csv)).fetch(List.of(AdsbFeedTest.AREA));
        assertEquals(List.of("27.4000", "27.2000", "27.1000", "27.3000"),
                out.stream().map(e -> e.uid().split("-")[2].split("_")[0]).toList());
    }

    @Test
    void confidenceIsRankedLikePython() throws Exception {
        // dropped (rank 0, below the default nominal): l, low, 25, 29.9. kept: n, h, 30, 85, unreadable text.
        String csv = HEADER + row("27.01", "1", "l") + row("27.02", "1", "Low") + row("27.03", "1", "25") + row("27.04", "1", "29.9")
                + row("27.05", "1", "n") + row("27.06", "1", "h") + row("27.07", "1", "30") + row("27.08", "1", "85")
                + row("27.09", "1", "weird");
        List<String> kept = feed(new FakeHttp(csv)).fetch(List.of(AdsbFeedTest.AREA)).stream()
                .map(e -> e.uid().split("-")[2].split("_")[0]).sorted().toList();
        assertEquals(List.of("27.0500", "27.0600", "27.0700", "27.0800", "27.0900"), kept);
    }

    @Test
    void aBodyThatIsNotCsvIsAnErrorThatNamesTheStartOfTheResponse() {
        IOException e = assertThrows(IOException.class, () -> feed(new FakeHttp("Invalid MAP_KEY.")).fetch(List.of(AdsbFeedTest.AREA)));
        assertTrue(e.getMessage().contains("FIRMS returned no data") && e.getMessage().contains("Invalid MAP_KEY."), e.getMessage());
    }

    @Test
    void oneFailingSourceIsToleratedButAllFailingIsAnError() throws Exception {
        String csv = HEADER + row("27.50", "70", "h");
        HttpSource oneBad = (url, params) -> {
            if (url.contains("NOAA20")) {
                throw new IOException("HTTP 500");
            }
            return csv;
        };
        assertEquals(1, feed(oneBad).fetch(List.of(AdsbFeedTest.AREA)).size());
        HttpSource allBad = (url, params) -> {
            throw new IOException("HTTP 500");
        };
        assertThrows(IOException.class, () -> feed(allBad).fetch(List.of(AdsbFeedTest.AREA)));
        assertEquals(List.of(), feed((url, params) -> "").fetch(List.of()), "no areas: nothing to ask, nothing wrong");
    }

    @Test
    void aHeaderOnlyBodyGivesNoEventsAndNoError() throws Exception {
        assertEquals(List.of(), feed(new FakeHttp(HEADER)).fetch(List.of(AdsbFeedTest.AREA)));
    }

    @Test
    void aRowWithAnUnreadableNumberIsSkippedNotFatal() throws Exception {
        String csv = HEADER + "27.6,-82.4,hot,2026-01-01,0545,N,n,9.0,N\n" + "27.7,-82.4,340.0,2026-01-01,0545,N,n,9.0,N\n"
                + "27.8,-82.4,340.0,2026-01-01,0545,N,n,abc,N\n";
        List<CotEvent> out = feed(new FakeHttp(csv)).fetch(List.of(AdsbFeedTest.AREA));
        assertEquals(1, out.size());
        assertTrue(out.get(0).uid().contains("27.7000"));
    }

    @Test
    void quotedFieldsAndWindowsLineEndingsAreRead() throws Exception {
        String csv = HEADER.replace("\n", "\r\n") + "27.9,-82.4,340.0,2026-01-01,0545,\"N,1\",n,9.0,D\r\n\r\n"
                + "28.0,-82.4,340.0,2026-01-01,0545,\"say \"\"hi\"\"\",n,9.0,N\r\n";
        List<String> out = xml(feed(new FakeHttp(csv)).fetch(List.of(AdsbFeedTest.AREA)));
        assertEquals(2, out.size());
        assertTrue(out.get(0).contains("N,1"), out.get(0));
        assertTrue(out.get(1).contains("say") && out.get(1).contains("hi"), out.get(1));
    }

    @Test
    void theKeyNeverAppearsInAnErrorMessage() {
        Settings settings = new Settings();
        settings.setKeysFile(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "tak-feeds-no-such-keys-file").toString());
        KeyResolver resolver = new KeyResolver(settings, name -> name.equals(FirmsFeed.KEY_NAME) ? KEY : null);
        HttpSource failing = (url, params) -> {
            throw new IOException("GET " + url + " failed");
        };
        FirmsFeed f = new FirmsFeed(failing, FeedOptions.defaultsFor("firms"), resolver);
        FeedController c = new FeedController(List.of(f), () -> List.of(AdsbFeedTest.AREA), Map.of("firms", Duration.ofMillis(40)),
                new ControllerOptions(10_000, 5000), java.time.Clock.fixed(GoldenSupport.NOW, java.time.ZoneOffset.UTC));
        try {
            c.start();
            ControllerFixtures.await(() -> c.status().get("firms").lastError() != null, 3000, "the error");
            String e = c.status().get("firms").lastError();
            assertFalse(e.contains(KEY), e);
            assertTrue(e.contains("***"), e);
        } finally {
            c.stop();
        }
    }
}
