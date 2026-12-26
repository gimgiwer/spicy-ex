package android.media.session;

import android.media.MediaMetadata;

public final class MediaController {
    MediaMetadata metadata;
    PlaybackState playbackState;

    public MediaMetadata getMetadata() { return metadata; }
    public PlaybackState getPlaybackState() { return playbackState; }
}
