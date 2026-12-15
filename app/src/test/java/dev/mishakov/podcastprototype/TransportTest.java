// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import static dev.mishakov.podcastprototype.Samples.*;
import static org.junit.Assert.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Arrays;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.net.SocketTimeoutException;
import java.util.zip.GZIPOutputStream;
import org.junit.Test;

public class TransportTest {
    @Test public void fetchDoesNotTouchAudioOrArtwork() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        Transport t = new Transport(url -> {
            hits.incrementAndGet();
            assertEquals(FEED,url.toString());
            return new Connection(url,rss("<image><url>https://media.example.org/art.png</url></image>"+SONG));
        });
        assertEquals(1,t.feed(FEED).episodes.size());
        assertEquals(1,hits.get());
    }

    @Test public void followsHttpsWithoutOriginalQueryAndHandlesGzip() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        Transport t = new Transport(url -> {
            Connection c = new Connection(url,rss());
            if (hits.getAndIncrement()==0) {
                c.status=302;
                c.location="/new-feed";
            } else {
                assertEquals("https://example.org/new-feed",url.toString());
                c.encoding="gzip";
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                try(GZIPOutputStream g=new GZIPOutputStream(bytes)){g.write(c.response);}
                c.response=bytes.toByteArray();
            }
            return c;
        });
        assertEquals(1,t.feed(FEED+"?secret").episodes.size());
        assertEquals(2,hits.get());
    }

    private static byte[] largeGzip(int chunks, boolean complete) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bytes)) {
            gz.write(rss("").replace("</channel></rss>", "").getBytes(StandardCharsets.UTF_8));
            for (int i=0; i<330; i++) gz.write(SONG.replace("1.mp3", "entry" + i + ".mp3").getBytes(StandardCharsets.UTF_8));
            // A repeating, benign XML field simulates large show/episode notes.
            // Do not allocate all the decoded data merely to exercise streaming.
            byte[] filler = new byte[16*1024];
            Arrays.fill(filler, (byte)'x');
            byte[] open = "<extra><![CDATA[".getBytes(StandardCharsets.UTF_8);
            byte[] close = "]]></extra>".getBytes(StandardCharsets.UTF_8);
            for (int i=0; i<chunks; i++) {
                gz.write(open);
                gz.write(filler);
                gz.write(close);
            }
            if (complete) gz.write("</channel></rss>".getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }

    private static Transport compressed(byte[] bytes) {
        return new Transport(url -> {
            assertEquals(FEED, url.toString());
            Connection c = new Connection(url, "");
            c.response = bytes;
            c.encoding = "gzip";
            return c;
        });
    }

    @Test public void streamsLargeGzipAndRetainsOnlyFirst300PlayableItems() throws Exception {
        assertTrue(720L * 16 * 1024 > 8L * 1024 * 1024);
        Podcast show = compressed(largeGzip(720, true)).feed(FEED);
        assertEquals(300, show.episodes.size());
        assertEquals("https://media.example.org/entry0.mp3", show.episodes.get(0).audio);
        assertEquals("https://media.example.org/entry299.mp3", show.episodes.get(299).audio);
        assertEquals(Problem.XML, assertThrows(Problem.class,
                () -> compressed(largeGzip(720, false)).feed(FEED)).getMessage());
    }

    @Test public void enforcesDecodedLimitWhileDistinguishingMalformedAndUnsupportedBodies() throws Exception {
        assertEquals(Problem.LIMIT, assertThrows(Problem.class,
                () -> compressed(largeGzip(Rss.MAX_BYTES / (16*1024) + 1, true)).feed(FEED)).getMessage());
        assertEquals(Problem.XML, assertThrows(Problem.class, () -> compressed(new byte[]{1,2,3}).feed(FEED)).getMessage());
        Transport html = new Transport(url -> {
            Connection c = new Connection(url, "<html/>");
            c.mime = "text/html";
            return c;
        });
        assertEquals(Problem.FORMAT, assertThrows(Problem.class, () -> html.feed(FEED)).getMessage());
    }

    @Test public void propagatesNetworkTimeoutInsteadOfReportingDamagedXml() {
        Transport t = new Transport(url -> new Connection(url, rss()) {
            @Override public InputStream getInputStream() {
                return new InputStream() {
                    int offset;
                    @Override public int read() throws IOException {
                        if (offset >= response.length / 2) throw new SocketTimeoutException();
                        return response[offset++] & 0xff;
                    }
                    @Override public int read(byte[] out, int start, int count) throws IOException {
                        if (count == 0) return 0;
                        out[start] = (byte)read();
                        return 1;
                    }
                };
            }
        });
        SocketTimeoutException timed = assertThrows(SocketTimeoutException.class, () -> t.feed(FEED));
        assertEquals(Problem.WAIT, Problem.Companion.message(timed, Problem.OFFLINE));
    }

    @Test public void rejectsDeclarationSplitAcrossReadsAndBoundsSingleAttribute() {
        Transport t = new Transport(url -> new Connection(url, "<!DOCTYPE rss [<!ENTITY boom 'x'>]>" + rss()) {
            @Override public InputStream getInputStream() {
                return new ByteArrayInputStream(response) {
                    @Override public synchronized int read(byte[] out, int offset, int count) {
                        return super.read(out, offset, Math.min(count, 1));
                    }
                    @Override public synchronized int available() { return 0; }
                };
            }
        });
        assertEquals(Problem.UNSAFE, assertThrows(Problem.class, () -> t.feed(FEED)).getMessage());
        char[] oversized = new char[65_540];
        Arrays.fill(oversized, 'x');
        Transport giant = new Transport(url -> new Connection(url, rss().replace("<channel>", "<channel extra='"
                + new String(oversized) + "'>")));
        assertEquals(Problem.XML_LIMIT, assertThrows(Problem.class, () -> giant.feed(FEED)).getMessage());
    }

    @Test public void blocksDowngradeRedirectLoopAndHtml() {
        for(String location : new String[]{"http://example.net/down", "file:///test", FEED}) {
            AtomicInteger hits=new AtomicInteger();
            Transport t = new Transport(url -> {
                hits.incrementAndGet();
                Connection c = new Connection(url,rss());
                c.status=307;
                c.location=location;
                return c;
            });
            assertThrows(Problem.class,()->t.feed(FEED));
            assertTrue(hits.get()<=6);
            if(!FEED.equals(location))assertEquals(1,hits.get());
        }
        Transport web=new Transport(url->{Connection c=new Connection(url,"<html/>");c.mime="text/html";return c;});
        assertThrows(Problem.class, () -> web.feed(FEED));
        assertThrows(Problem.class, () -> web.audio(TRACK));
    }

    @Test public void rangeAndRewindWithRealBytes() throws Exception {
        byte[] pcm = new byte[150000];
        for(int i=0;i<pcm.length;i++)pcm[i]=(byte)(i%97);
        Transport t = new Transport(url -> new Connection(url,"") {
            @Override public int getResponseCode(){
                assertFalse(getInstanceFollowRedirects());
                assertTrue(getConnectTimeout()>0 && getReadTimeout()>0);
                assertEquals("identity",getRequestProperty("Accept-Encoding"));
                int from=Integer.parseInt(getRequestProperty("Range").split("[=-]")[1]);
                int to=Math.min(from+40000,pcm.length);
                response=Arrays.copyOfRange(pcm,from,to);
                range="bytes "+from+"-"+(to-1)+"/"+pcm.length;
                mime="audio/mpeg";
                return 206;
            }
        });
        try(Transport.Audio a=t.audio(TRACK)) {
            assertEquals(pcm.length,a.size());
            byte[] out=new byte[7000];
            for(int p: new int[]{0,6,1500,38000,40000,120000,100,146000}) {
                int n=a.readAt(p,out,1,6800);
                assertTrue(n>0);
                assertArrayEquals(Arrays.copyOfRange(pcm,p,p+n),Arrays.copyOfRange(out,1,n+1));
            }
            assertEquals(-1,a.readAt(pcm.length,out,0,1));
            assertEquals(0,a.readAt(0,out,0,0));
        }
    }

    @Test public void rejectsWrongOffsetAndTruncatedData() throws Exception {
        Transport t=new Transport(url->{Connection c=new Connection(url,"bad");c.mime="audio/mp3";c.status=206;c.range="bytes 95-97/100";return c;});
        assertThrows(IOException.class,()->t.audio(TRACK));
        Transport t2=new Transport(url->{Connection c=new Connection(url,"123");c.mime="audio/mp3";c.status=206;c.range="bytes 0-5/6";return c;});
        try (Transport.Audio a=t2.audio(TRACK)) {
            assertEquals(3,a.readAt(0,new byte[6],0,6));
            assertThrows(IOException.class,()->a.readAt(3,new byte[6],0,6));
        }
    }
}
