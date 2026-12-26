package android.media;

/** Minimal JVM stub for {@link MediaMetadata} rating keys. */
public final class Rating {
    private final int style;

    public Rating(int style) {
        this.style = style;
    }

    public int getRatingStyle() {
        return style;
    }
}
