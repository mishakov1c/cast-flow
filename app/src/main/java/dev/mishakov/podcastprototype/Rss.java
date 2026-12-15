// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.parsers.SAXParserFactory;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

final class Rss {
    static final int MAX_BYTES = 8 * 1024 * 1024;
    static final int MAX_ITEMS = 300;
    private static final Pattern DTD = Pattern.compile("<!\\s*(?:DOCTYPE|ENTITY)\\b", Pattern.CASE_INSENSITIVE);

    static Podcast parse(String source, byte[] bytes) throws Problem {
        String url = Link.https(source);
        if (bytes.length > MAX_BYTES) throw new Problem(Problem.LIMIT);
        final String xml;
        try {
            xml = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new Problem("Неизвестная кодировка. Для прототипа нужна лента UTF-8.");
        }
        // Never feed an alternate byte stream to the XML parser after checking it.
        // Android's XMLReader lacks several JAXP switches. Both the DTD guard and
        // throwing resolver are mandatory, independently of parser feature support.
        if (xml.indexOf('\0') >= 0 || DTD.matcher(xml).find()) throw new Problem(Problem.UNSAFE);
        Reader reader = new Reader();
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setValidating(false);
            XMLReader parser = factory.newSAXParser().getXMLReader();
            disable(parser, "http://xml.org/sax/features/external-general-entities");
            disable(parser, "http://xml.org/sax/features/external-parameter-entities");
            disable(parser, "http://apache.org/xml/features/nonvalidating/load-external-dtd");
            parser.setEntityResolver((pub, sys) -> { throw new SAXException("external"); });
            parser.setContentHandler(reader);
            parser.setErrorHandler(reader);
            parser.parse(new InputSource(new StringReader(xml.startsWith("\uFEFF") ? xml.substring(1) : xml)));
        } catch (Exception ex) {
            throw new Problem(reader.failure == null ? Problem.XML : reader.failure);
        }
        if (!reader.channel || reader.show.isEmpty()) throw new Problem(Problem.FORMAT);
        if (reader.items.isEmpty()) throw new Problem(Problem.EMPTY);
        List<Podcast.Episode> episodes = new ArrayList<>();
        for (Item item : reader.items) episodes.add(new Podcast.Episode(url, reader.show,
                item.title.isEmpty() ? "Выпуск без названия" : item.title, item.audio,
                item.seconds, item.published));
        return new Podcast(url, reader.show, episodes);
    }

    private static void disable(XMLReader reader, String feature) {
        try { reader.setFeature(feature, false); } catch (SAXException unsupported) { /* lexical guard above */ }
    }

    static int duration(String duration) {
        String[] parts = duration.trim().split(":", -1);
        if (parts.length > 3) return 0;
        long total = 0;
        for (int i = 0; i < parts.length; i++) {
            if (!parts[i].matches("[0-9]{1,6}")) return 0;
            int value = Integer.parseInt(parts[i]);
            if (i > 0 && value >= 60) return 0;
            total = total * 60 + value;
        }
        return total > 604800 ? 0 : (int) total;
    }

    static long date(String date) {
        try {
            return ZonedDateTime.parse(date.trim().replaceFirst("(?i) UTC$", " GMT"), DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli();
        } catch (DateTimeParseException ex) { return 0; }
    }

    static String displayText(CharSequence raw) {
        // Metadata is plain text, never HTML or an automatically opened hyperlink.
        String value = raw.toString().replaceAll("[\\p{Cntrl}\\u202A-\\u202E\\u2066-\\u2069]+", " ")
                .replaceAll("\\s+", " ").trim();
        if (value.length() <= 220) return value;
        return value.substring(0, Character.isHighSurrogate(value.charAt(218)) ? 218 : 219) + "…";
    }

    private static final class Item {
        String title = "", audio;
        int seconds;
        long published;
    }

    private static final class Reader extends DefaultHandler {
        final List<Item> items = new ArrayList<>();
        final Set<String> audio = new HashSet<>();
        final StringBuilder text = new StringBuilder();
        boolean channel, inChannel;
        int depth, elements, recording;
        String show = "", field, failure;
        Item item;

        void reject(String reason) throws SAXException {
            failure = reason;
            throw new SAXException("rejected");
        }

        @Override public void startElement(String uri, String name, String qname, Attributes attrs) throws SAXException {
            if (++depth > 48 || ++elements > 160000 || attrs.getLength() > 120) reject(Problem.LIMIT);
            boolean plain = uri.isEmpty();
            if (depth == 1) {
                if (!plain || !"rss".equals(name) || !"2.0".equals(attrs.getValue("", "version")))
                    reject(Problem.FORMAT);
            } else if (depth == 2 && plain && "channel".equals(name)) {
                if (channel) reject(Problem.FORMAT);
                channel = inChannel = true;
            } else if (inChannel && depth == 3 && plain) {
                if ("title".equals(name)) begin("show");
                else if ("item".equals(name) && items.size() < MAX_ITEMS) item = new Item();
            } else if (depth == 4 && item != null) {
                if (plain && ("title".equals(name) || "pubDate".equals(name))) begin(name);
                else if ("duration".equals(name) && (uri.contains("itunes.com") || plain)) begin("duration");
                else if (plain && "enclosure".equals(name) && item.audio == null) {
                    try {
                        String url = Link.https(attrs.getValue("", "url"));
                        if (Link.playable(attrs.getValue("", "type"), url)) item.audio = url;
                    } catch (Problem invalid) { /* Skip just this enclosure. */ }
                }
            }
        }

        void begin(String tag) { field = tag; recording = depth; text.setLength(0); }

        @Override public void characters(char[] buffer, int start, int count) {
            if (recording != 0 && text.length() < 1024) text.append(buffer, start, Math.min(count, 1024 - text.length()));
        }

        @Override public void endElement(String uri, String name, String qname) {
            if (depth == recording) {
                String value = displayText(text);
                switch (field) {
                    case "show": show = value; break;
                    case "title": item.title = value; break;
                    case "pubDate": item.published = date(value); break;
                    case "duration": item.seconds = duration(value); break;
                }
                recording = 0;
            }
            if (depth == 3 && item != null) {
                if (item.audio != null && audio.add(item.audio)) items.add(item);
                item = null;
            }
            if (depth == 2) inChannel = false;
            depth--;
        }
    }
}
