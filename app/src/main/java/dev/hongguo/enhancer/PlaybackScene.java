package dev.hongguo.enhancer;

enum PlaybackScene {
    EPISODES("episodes"), FEED("feed");

    final String label;

    PlaybackScene(String label) { this.label = label; }

    static PlaybackScene forActivity(String name) {
        if (name.endsWith(".ShortSeriesActivity") || name.endsWith(".ShortSeriesLandActivity")) return EPISODES;
        if (name.endsWith(".MainFragmentActivity")) return FEED;
        return null;
    }
}
