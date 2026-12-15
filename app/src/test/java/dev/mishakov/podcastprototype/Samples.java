// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import java.net.HttpURLConnection;
import java.net.URL;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

final class Samples {
    static final String FEED = "https://example.org/podcast.rss";
    static final String TRACK = "https://media.example.org/1.mp3";
    static final String SONG = "<item><title><![CDATA[Звук & город]]></title><pubDate>Sat, 28 Nov 2026 10:00:00 +0700</pubDate>"
            + "<itunes:duration>1:02:03</itunes:duration><enclosure type='audio/mpeg' length='32' url='" + TRACK + "'/></item>";
    static String rss(String items) {
        return "<?xml version='1.0' encoding='UTF-8'?><rss version='2.0' xmlns:itunes='http://www.itunes.com/dtds/podcast-1.0.dtd'>"
                + "<channel><title>Студия &amp; тест</title>" + items + "</channel></rss>";
    }
    static String rss() { return rss(SONG); }

    static class Connection extends HttpURLConnection {
        byte[] response;
        String location, range, encoding, mime;
        int status = 200;
        boolean closed;
        Connection(URL url, String xml) {
            super(url);
            this.response = xml.getBytes(StandardCharsets.UTF_8);
            mime = "application/rss+xml";
        }
        @Override public String getHeaderField(String name) {
            if ("Location".equalsIgnoreCase(name)) return location;
            if ("Content-Range".equalsIgnoreCase(name)) return range;
            return null;
        }
        @Override public long getContentLengthLong() { return response.length; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(response); }
        @Override public String getContentType() { return mime; }
        @Override public String getContentEncoding() { return encoding; }
        @Override public void connect() { }
        @Override public boolean usingProxy() { return false; }
        @Override public void disconnect() { closed = true; }
        @Override public int getResponseCode() { return status; }
    }
}
