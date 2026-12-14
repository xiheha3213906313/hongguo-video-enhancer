package dev.hongguo.enhancer;

enum PlaybackScene {
    EPISODES("episodes"), FEED("feed");

    final String label;

    PlaybackScene(String label) { this.label = label; }

    enum Host { WAIT, ACCEPT, REJECT }

    static Host host(boolean attached, String activity, boolean screenReady) {
        if (!attached || activity == null) return Host.WAIT;
        if (forActivity(activity) == null) return Host.REJECT;
        return screenReady ? Host.ACCEPT : Host.WAIT;
    }

    static boolean codecTarget(boolean tagged, Resolution.Size viewport, Resolution.Size screen) {
        if (tagged) return true;
        // Do not claim thumbnails or small auxiliary surfaces in the feed.
        return viewport != null && screen != null && viewport.width() * 2L >= screen.width()
                && viewport.height() * 4L >= screen.height();
    }

    static PlaybackScene forActivity(String name) {
        if (name == null) return null;
        if (name.endsWith(".ShortSeriesActivity") || name.endsWith(".ShortSeriesLandActivity")) return EPISODES;
        if (name.endsWith(".MainFragmentActivity")) return FEED;
        return null;
    }
}
