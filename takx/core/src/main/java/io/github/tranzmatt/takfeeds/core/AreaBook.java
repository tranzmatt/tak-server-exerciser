package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.io.StringReader;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** The filled areas tak-feeds put on the map, here or from another client, so that a point can be explained. Safe to use from any thread. */
public final class AreaBook {
    static final int MAX_SHAPES = 2000;
    static final int MAX_TEXT = 1000;
    private static final int MAX_DESCRIBED = 3;
    private static final int MAX_POINTS = 200; // the feeds send 41
    private static final int MAX_XML = 100_000; // not worth parsing; ours are a few thousand characters
    private static final Duration LONGEST = Duration.ofDays(1); // no feed asks for longer
    private static final String OWN_UIDS = "exerciser-";
    private static final Pattern ZONE_NUMBER = Pattern.compile(" \\(zone \\d+\\)$");

    private record Shape(List<double[]> ring, String text, Instant stale) {}

    private final Map<String, Shape> shapes = new LinkedHashMap<>();

    private final Clock clock;

    public AreaBook(Clock clock) {
        this.clock = clock;
    }

    /** Remembers {@code xml} if it is a filled tak-feeds area; anything else is ignored. */
    public void note(String xml) {
        if (xml.length() > MAX_XML || !xml.contains("u-d-f")) {
            return; // most events are points; do not parse them
        }
        try {
            Element event = parse(xml);
            if (!"u-d-f".equals(event.getAttribute("type")) || !event.getAttribute("uid").startsWith(OWN_UIDS)) {
                return; // other people's drawings are left alone
            }
            List<double[]> ring = new ArrayList<>();
            NodeList links = event.getElementsByTagName("link");
            if (links.getLength() > MAX_POINTS) {
                return;
            }
            for (int i = 0; i < links.getLength(); i++) {
                String[] at = ((Element) links.item(i)).getAttribute("point").split(",");
                ring.add(new double[] {Double.parseDouble(at[1]), Double.parseDouble(at[0])}); // "lat,lon" here, {lon, lat} in a ring
            }
            // TAKX fills only a shape that ends where it starts
            if (ring.size() < 4 || ring.get(0)[0] != ring.get(ring.size() - 1)[0]
                    || ring.get(0)[1] != ring.get(ring.size() - 1)[1]) {
                return;
            }
            NodeList contacts = event.getElementsByTagName("contact");
            String name = contacts.getLength() == 0 ? "Area" : ((Element) contacts.item(0)).getAttribute("callsign");
            NodeList remarks = event.getElementsByTagName("remarks");
            String text = ZONE_NUMBER.matcher(name).replaceFirst("")
                    + (remarks.getLength() == 0 ? "" : "\n" + remarks.item(0).getTextContent());
            if (text.length() > MAX_TEXT) {
                text = text.substring(0, MAX_TEXT) + "…";
            }
            Instant now = clock.instant();
            Instant stale = Instant.parse(event.getAttribute("stale"));
            Instant latest = now.plus(LONGEST);
            keep(event.getAttribute("uid"), new Shape(ring, text, stale.isAfter(latest) ? latest : stale), now);
        } catch (IOException | SAXException | ParserConfigurationException | IllegalArgumentException
                | ArrayIndexOutOfBoundsException | DateTimeParseException e) {
            // not an event we can read, so there is nothing to explain
        }
    }

    private synchronized void keep(String uid, Shape shape, Instant now) {
        shapes.remove(uid); // so that one sent again counts as new
        shapes.put(uid, shape);
        dropStale(now);
        var oldest = shapes.values().iterator();
        while (shapes.size() > MAX_SHAPES) {
            oldest.next();
            oldest.remove();
        }
    }

    private void dropStale(Instant now) {
        shapes.values().removeIf(s -> !s.stale().isAfter(now));
    }

    /** The name and text of each area covering the point, or empty if none does. */
    public synchronized Optional<String> describe(double lat, double lon, Instant now) {
        dropStale(now);
        Set<String> found = new LinkedHashSet<>(); // the zones of one alert say the same thing
        for (Shape s : shapes.values()) {
            if (Geo.pointInRing(lat, lon, s.ring())) {
                found.add(s.text());
            }
        }
        if (found.isEmpty()) {
            return Optional.empty();
        }
        List<String> shown = new ArrayList<>(found);
        if (shown.size() > MAX_DESCRIBED) {
            int more = shown.size() - MAX_DESCRIBED;
            shown = new ArrayList<>(shown.subList(0, MAX_DESCRIBED));
            shown.add("+" + more + " more");
        }
        return Optional.of(String.join("\n\n", shown));
    }

    synchronized int size() {
        return shapes.size();
    }

    private static Element parse(String xml) throws IOException, SAXException, ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new DefaultHandler()); // do not print to stderr
        return builder.parse(new InputSource(new StringReader(xml))).getDocumentElement();
    }
}
