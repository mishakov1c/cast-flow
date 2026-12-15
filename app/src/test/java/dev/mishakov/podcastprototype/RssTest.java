// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import org.junit.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.Assert.*;
import static dev.mishakov.podcastprototype.Samples.*;

public class RssTest {
    private Podcast parse(String xml) throws Problem { return Rss.parse(FEED, xml.getBytes(StandardCharsets.UTF_8)); }

    @Test public void actualRssShape() throws Exception {
        Podcast show = parse("\uFEFF" + rss());
        assertEquals("Студия & тест", show.title);
        assertEquals(1, show.episodes.size());
        Podcast.Episode ep = show.episodes.get(0);
        assertEquals("Звук & город", ep.title);
        assertEquals(3723, ep.seconds);
        assertEquals(TRACK, ep.audio);
        assertTrue(ep.published > 0);
        assertTrue(Rss.date("Sat, 12 Dec 2026 17:25:41 UTC") > 0);
    }
    @Test public void skipsVideoUnsafeAndDuplicates() throws Exception {
        String item = "<item><enclosure type='audio/mpeg' url='https://media.example.org/2.mp3?x=3&amp;y=9'/></item>";
        Podcast show = parse(rss(SONG.replace("audio/mpeg", "video/mp4") + SONG.replace("https:", "http:") + SONG + SONG + item));
        assertEquals(2, show.episodes.size());
        assertEquals("https://media.example.org/2.mp3?x=3&y=9", show.episodes.get(1).audio);
        assertEquals("Выпуск без названия", show.episodes.get(1).title);
    }
    @Test public void nullDurationNotFatal() {
        assertEquals(0, Rss.duration("x"));
        assertEquals(0, Rss.duration("-42"));
        assertEquals(0, Rss.duration("10:60"));
        assertEquals(0, Rss.duration("999999:12:34"));
        assertEquals(603, Rss.duration("10:03"));
        assertEquals(102, Rss.duration("102"));
    }
    @Test public void rejectsWrongAndIncompleteFeedsEvenAfterValidEnclosure() {
        assertEquals(Problem.FORMAT, assertThrows(Problem.class, () -> parse("<html/>")).getMessage());
        assertEquals(Problem.EMPTY, assertThrows(Problem.class, () -> parse(rss(""))).getMessage());
        assertEquals(Problem.XML, assertThrows(Problem.class, () -> parse(rss().replace("</rss>", ""))).getMessage());
        assertThrows(Problem.class, () -> parse(rss(SONG.replace("audio/mpeg","video/mp4"))));
        assertThrows(Problem.class, () -> parse(rss(SONG.replace("https://", "file://"))));
        assertThrows(Problem.class, () -> parse(rss(SONG.replace("https://", "http://"))));
    }
    @Test public void rejectsDoctypeBeforeParsing() {
        for (String x : new String[]{"<!DOCTYPE rss SYSTEM 'https://never.invalid/xxe'>",
                "<!DOCTYPE rss [<!ENTITY file SYSTEM 'file:///not-a-file'>]>",
                "<!DOCTYPE rss [<!ENTITY x 'boom'>]>", "<!ENTITY x 'x'>", "\u0000<rss>"}) {
            assertEquals(Problem.UNSAFE,assertThrows(Problem.class,()->parse(x+rss())).getMessage());
        }
    }
    @Test public void capsXmlAndDoesNotSavePartialList() throws Exception {
        assertThrows(Problem.class, () -> Rss.parse(FEED,new byte[Rss.MAX_BYTES+1]));
        assertThrows(Problem.class, () -> parse(rss("<a>".repeat(60) + "</a>".repeat(60))));
        StringBuilder many=new StringBuilder();
        for(int i=1;i<=Rss.MAX_ITEMS+1;i++) many.append(SONG.replace("1.mp3",i+".mp3"));
        assertEquals(Rss.MAX_ITEMS,parse(rss(many.toString())).episodes.size());
        assertThrows(Problem.class, () -> parse(rss(many.toString()) + "broken"));
    }
    @Test public void requiresHttpsPublicNameAndNeverEchoesSecret() throws Exception {
        for(String link:new String[]{"", "example.org", "http://example.org/f", "file:///test",
                "https://localhost/", "https://127.0.0.1/", "https://[::1]/", "https://media.local/",
                "https://u:secret@example.org/", "https://example.org:80888/test", "https://test.com/a b?secret"}) {
            Problem error=assertThrows(Problem.class, ()->Link.https(link));
            assertFalse(error.getMessage().contains("secret"));
            assertNull(error.getCause());
        }
        assertEquals("https://example.org/feed?q=%2Fx",Link.https(" HTTPS://EXAMPLE.ORG:443/feed?q=%2Fx#unused "));
    }
}
