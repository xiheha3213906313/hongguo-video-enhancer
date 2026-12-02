package dev.hongguo.enhancer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class PlaybackSceneTest {
    @Test public void identifiesPortraitAndLandscapeEpisodes() {
        assertEquals(PlaybackScene.EPISODES, PlaybackScene.forActivity(
                "com.dragon.read.component.shortvideo.impl.ShortSeriesActivity"));
        assertEquals(PlaybackScene.EPISODES, PlaybackScene.forActivity(
                "com.dragon.read.component.shortvideo.impl.fullscreen.ShortSeriesLandActivity"));
    }
}
