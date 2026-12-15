// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import static dev.mishakov.podcastprototype.Samples.*;
import static org.junit.Assert.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Arrays;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
