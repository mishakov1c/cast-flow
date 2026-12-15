// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static dev.mishakov.podcastprototype.Samples.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public class LibraryTest {
    @Test public void cleanInstallRefreshDuplicatePersistenceAndDelete() throws Exception {
        Library db=new Library(RuntimeEnvironment.getApplication());
        assertTrue(db.load().shows.isEmpty());
        Podcast show=Rss.parse(FEED,rss().getBytes("UTF-8"));
        db.save(show,false);
        db.position(show.episodes.get(0),45000);
        assertThrows(Problem.class,()->db.save(show,false));
        db.close();
        Library reopened=new Library(RuntimeEnvironment.getApplication());
        assertEquals(1,reopened.load().shows.size());
        assertEquals(45000,reopened.load().position(show.episodes.get(0)));
        Podcast fresh=Rss.parse(FEED,rss(SONG+SONG.replace("1.mp3","2.mp3")).getBytes("UTF-8"));
        reopened.save(fresh,true);
        Library.State state=reopened.load();
        assertEquals(2,state.feed.size());
        assertTrue(state.last.same(show.episodes.get(0)));
        assertEquals(45000,state.position(state.last));
        reopened.remove(FEED);
        assertTrue(reopened.load().feed.isEmpty());
        assertNull(reopened.load().last);
        reopened.close();
    }
}
