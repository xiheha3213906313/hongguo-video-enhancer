package dev.hongguo.enhancer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class PlaybackSceneTest {
    @Test public void waitsForTheActualHostAndNeverAdoptsOtherActivities() {
        String feed = "com.dragon.read.pages.MainFragmentActivity";
        assertEquals(PlaybackScene.FEED, PlaybackScene.forActivity(feed));
        assertEquals(PlaybackScene.Host.WAIT, PlaybackScene.host(false, feed, true));
        assertEquals(PlaybackScene.Host.WAIT, PlaybackScene.host(true, null, true));
        assertEquals(PlaybackScene.Host.WAIT, PlaybackScene.host(true, feed, false));
        assertEquals(PlaybackScene.Host.ACCEPT, PlaybackScene.host(true, feed, true));
        assertEquals(PlaybackScene.Host.REJECT, PlaybackScene.host(true, "other.SettingsActivity", true));
    }

    @Test public void ignoresSmallUnidentifiedDecoderTargets() {
        Resolution.Size screen = new Resolution.Size(1080, 2400);
        org.junit.Assert.assertFalse(PlaybackScene.codecTarget(false, null, screen));
        org.junit.Assert.assertFalse(PlaybackScene.codecTarget(false, new Resolution.Size(240, 320), screen));
        org.junit.Assert.assertTrue(PlaybackScene.codecTarget(false, new Resolution.Size(1080, 1920), screen));
        org.junit.Assert.assertTrue(PlaybackScene.codecTarget(true, null, null));
    }

    @Test public void identifiesPortraitAndLandscapeEpisodes() {
        assertEquals(PlaybackScene.EPISODES, PlaybackScene.forActivity(
                "com.dragon.read.component.shortvideo.impl.ShortSeriesActivity"));
        assertEquals(PlaybackScene.EPISODES, PlaybackScene.forActivity(
                "com.dragon.read.component.shortvideo.impl.fullscreen.ShortSeriesLandActivity"));
    }
}
