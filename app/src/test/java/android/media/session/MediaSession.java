package android.media.session;

import android.media.MediaMetadata;

import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/** Re-enters the same hooks on app and publisher writes, matching real Android defaults. */
public final class MediaSession {
    private final MediaController controller = new MediaController();
    private final BiFunction<MediaSession, MediaMetadata, MediaMetadata> before;
    private final BiConsumer<MediaSession, Boolean> afterActive;
    private final BiConsumer<MediaSession, PlaybackState> afterState;
    private boolean active;
    public int writes;

    public MediaSession(BiFunction<MediaSession, MediaMetadata, MediaMetadata> before) {
        this(before, null, null);
    }

    public MediaSession(BiFunction<MediaSession, MediaMetadata, MediaMetadata> before,
                        BiConsumer<MediaSession, Boolean> afterActive,
                        BiConsumer<MediaSession, PlaybackState> afterState) {
        this.before = before;
        this.afterActive = afterActive;
        this.afterState = afterState;
    }

    public MediaController getController() { return controller; }
    public boolean isActive() { return active; }

    public void setActive(boolean active) {
        this.active = active;
        if (afterActive != null) afterActive.accept(this, active);
    }

    public void setPlaybackState(PlaybackState state) {
        controller.playbackState = state;
        if (afterState != null) afterState.accept(this, state);
    }

    public void setMetadata(MediaMetadata metadata) {
        controller.metadata = before.apply(this, metadata);
        writes++;
    }
}
