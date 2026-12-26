package com.eza.spicyex.hooks;

import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.Rating;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;

import com.eza.spicyex.Settings;
import com.eza.spicyex.SpotifyTrack;
import com.eza.spicyex.lyrics.LyricsDocument;
import com.eza.spicyex.lyrics.LyricsLine;
import com.eza.spicyex.settings.SettingsStore;
import com.eza.spicyex.testsupport.FakeAndroidContext;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ColorOsLyricsPublisherTest {
    private final FakeAndroidContext context = new FakeAndroidContext();
    private final SettingsStore settings = new SettingsStore(context);
    private final LyricsSessionManager manager = new LyricsSessionManager(
            context, new Handler(), null, null, () -> 1000L);
    private final ArrayDeque<Runnable> jobs = new ArrayDeque<>();
    private final AtomicInteger parcelBytes = new AtomicInteger(1024);
    private final ColorOsLyricsPublisher publisher = new ColorOsLyricsPublisher(
            context, manager, jobs::add, meta -> parcelBytes.get());
    private MediaSession newSession() {
        return new MediaSession(
                publisher::beforeMetadata,
                publisher::onSessionActive,
                publisher::onPlaybackState);
    }

    private final MediaSession session = newSession();
    private final LyricsSessionManager.Snapshot song = snapshot("spotify:track:abc", 1);

    {
        session.setActive(true);
        session.setPlaybackState(new PlaybackState(PlaybackState.STATE_PLAYING));
    }

    private static LyricsSessionManager.Snapshot snapshot(String uri, int generation) {
        SpotifyTrack track = new SpotifyTrack("Sample", "Artist", "Album", uri, 0, "", 0, "", 10000, false);
        return new LyricsSessionManager.Snapshot(track, uri, generation, "ready", true, 0, 0, 1);
    }

    private static MediaMetadata metadata(String id) {
        return new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_MEDIA_ID, id)
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Sample")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Artist")
                .putString("spotify.extra", "preserved").build();
    }

    private static LyricsDocument document() {
        LyricsDocument doc = new LyricsDocument();
        doc.type = "Line";
        LyricsLine line = new LyricsLine();
        line.text = "Sample text";
        line.startMs = 1250;
        doc.lines.add(line);
        return doc;
    }

    private void start() {
        settings.put(Settings.COLOROS_LYRICS, true);
        publisher.start();
        publisher.onSessionChanged(song);
        publisher.onDocumentChanged(song, document());
    }

    private MediaMetadata current() { return session.getController().getMetadata(); }
    private JsonObject info() { return JsonParser.parseString(current().getString("lyricInfo")).getAsJsonObject(); }

    @Test public void onlyAnExplicitOptInHoldsOneSubscriptionAndOnePollingLease() throws Exception {
        Field policyField = LyricsSessionManager.class.getDeclaredField("policy");
        policyField.setAccessible(true);
        LyricsSessionPolicy policy = (LyricsSessionPolicy) policyField.get(manager);
        Field listeners = LyricsSessionManager.class.getDeclaredField("subscriptions");
        listeners.setAccessible(true);
        List<?> subscriptions = (List<?>) listeners.get(manager);
        publisher.start();
        assertEquals(0, policy.pollingDemandCount());
        assertTrue(subscriptions.isEmpty());
        settings.put(Settings.COLOROS_LYRICS, true);
        assertEquals(1, policy.pollingDemandCount());
        assertEquals(1, subscriptions.size());
        settings.put(Settings.COLOROS_LYRICS, false);
        assertEquals(0, policy.pollingDemandCount());
        assertTrue(subscriptions.isEmpty());
    }

    @Test public void asynchronousDeliveryPreservesHostFieldsAndDropsOnePixelPlaceholderWhenUriPresent() {
        Bitmap placeholder = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        Bitmap realArt = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888);
        Rating rating = new Rating(1);
        MediaMetadata host = new MediaMetadata.Builder(metadata("abc"))
                .putString(MediaMetadata.METADATA_KEY_ART_URI, "https://example.com/cover.jpg")
                .putBitmap(MediaMetadata.METADATA_KEY_ART, placeholder)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, realArt)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, 10000L)
                .putRating(MediaMetadata.METADATA_KEY_USER_RATING, rating)
                .build();
        session.setMetadata(host);
        start();
        jobs.remove().run();
        assertEquals(song.trackUri, info().get("songId").getAsString());
        assertEquals(0, info().get("lyricType").getAsInt());
        assertFalse(info().get("noLyric").getAsBoolean());
        assertEquals(1L, info().get("sessionGeneration").getAsLong());
        assertEquals("preserved", current().getString("spotify.extra"));
        assertEquals("1", current().getString("oplus.media.config"));
        assertEquals("https://example.com/cover.jpg", current().getString(MediaMetadata.METADATA_KEY_ART_URI));
        assertNull(current().getBitmap(MediaMetadata.METADATA_KEY_ART));
        assertSame(realArt, current().getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART));
        assertEquals(10000L, current().getLong(MediaMetadata.METADATA_KEY_DURATION));
        assertSame(rating, current().getRating(MediaMetadata.METADATA_KEY_USER_RATING));
        assertFalse(host.containsKey("lyricInfo"));
    }

    @Test public void castSessionActivatedBeforeFirstMetadataKeepsCastTagAndIsSkipped() {
        start();
        jobs.remove().run();
        MediaSession cast = newSession();
        publisher.onSessionConstructed(cast, "spotify-cast-session");
        cast.setActive(true);
        cast.setPlaybackState(new PlaybackState(PlaybackState.STATE_PLAYING));
        MediaMetadata castMeta = metadata(song.trackUri);
        cast.setMetadata(castMeta);
        assertSame(castMeta, cast.getController().getMetadata());
    }

    @Test public void setMetadataBeforeActiveAndPlayingPublishesOnceSessionBecomesValidAndClearsOnStop() {
        MediaSession late = newSession();
        MediaMetadata host = metadata(song.trackUri);
        late.setMetadata(host);
        start();
        jobs.remove().run();
        assertSame(host, late.getController().getMetadata());

        late.setActive(true);
        assertSame(host, late.getController().getMetadata());

        late.setPlaybackState(new PlaybackState(PlaybackState.STATE_PLAYING));
        JsonObject attached = JsonParser.parseString(
                late.getController().getMetadata().getString("lyricInfo")).getAsJsonObject();
        assertEquals(song.trackUri, attached.get("songId").getAsString());

        late.setPlaybackState(new PlaybackState(PlaybackState.STATE_STOPPED));
        JsonObject cleared = JsonParser.parseString(
                late.getController().getMetadata().getString("lyricInfo")).getAsJsonObject();
        assertTrue(cleared.get("noLyric").getAsBoolean());
        assertEquals("withdrawn", cleared.get("noLyricReason").getAsString());
        assertEquals(" ", cleared.get("lyric").getAsString());
    }

    @Test public void cleanTrackSwitchClearsOldLyricsWithPreviousTrackIdentity() {
        session.setMetadata(metadata(song.trackUri));
        start();
        jobs.remove().run();
        MediaMetadata nextTrack = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, "spotify:track:next")
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Next Song")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Next Artist")
                .build();
        session.setMetadata(nextTrack);
        assertTrue(info().get("noLyric").getAsBoolean());
        assertEquals("withdrawn", info().get("noLyricReason").getAsString());
        assertEquals(song.trackUri, info().get("songId").getAsString());
        assertEquals(" ", info().get("lyric").getAsString());
    }

    @Test public void placeholderBitmapIsPreservedWhenNoArtworkUriExists() {
        Bitmap onePx = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        MediaMetadata host = new MediaMetadata.Builder(metadata(song.trackUri))
                .putBitmap(MediaMetadata.METADATA_KEY_ART, onePx)
                .build();
        session.setMetadata(host);
        start();
        jobs.remove().run();
        assertSame(onePx, current().getBitmap(MediaMetadata.METADATA_KEY_ART));
    }

    @Test public void staleOwnPayloadEchoAfterWithdrawIsStrippedInsteadOfKept() {
        session.setMetadata(metadata(song.trackUri));
        start();
        jobs.remove().run();
        MediaMetadata echoed = current();
        settings.put(Settings.COLOROS_LYRICS, false);
        session.setMetadata(echoed);
        assertFalse(current().containsKey("lyricInfo"));
        assertFalse(current().containsKey("oplus.media.config"));
    }

    @Test public void withdrawingDoesNotOverwriteForeignLyricOnSameSession() {
        session.setMetadata(metadata(song.trackUri));
        start();
        jobs.remove().run();
        MediaMetadata foreign = new MediaMetadata.Builder(metadata(song.trackUri))
                .putString("lyricInfo", "{\"songName\":\"Other\",\"lyric\":\"[00:01.000]Other\"}")
                .build();
        session.setMetadata(foreign);
        settings.put(Settings.COLOROS_LYRICS, false);
        assertEquals("{\"songName\":\"Other\",\"lyric\":\"[00:01.000]Other\"}",
                current().getString("lyricInfo"));
    }

    @Test public void castInactiveInvalidStateAndAdSessionsAreSkipped() {
        start();
        jobs.remove().run();

        MediaSession cast = newSession();
        cast.setActive(true);
        cast.setPlaybackState(new PlaybackState(PlaybackState.STATE_PLAYING));
        publisher.onSessionConstructed(cast, "spotify-cast-session");
        MediaMetadata castMeta = metadata(song.trackUri);
        cast.setMetadata(castMeta);
        assertSame(castMeta, cast.getController().getMetadata());

        MediaSession inactive = newSession();
        inactive.setActive(false);
        inactive.setPlaybackState(new PlaybackState(PlaybackState.STATE_PLAYING));
        MediaMetadata inactiveMeta = metadata(song.trackUri);
        inactive.setMetadata(inactiveMeta);
        assertSame(inactiveMeta, inactive.getController().getMetadata());

        MediaSession stopped = newSession();
        stopped.setActive(true);
        stopped.setPlaybackState(new PlaybackState(PlaybackState.STATE_STOPPED));
        MediaMetadata stoppedMeta = metadata(song.trackUri);
        stopped.setMetadata(stoppedMeta);
        assertSame(stoppedMeta, stopped.getController().getMetadata());

        MediaMetadata ad = new MediaMetadata.Builder(metadata(song.trackUri))
                .putLong(ColorOsLyricsPublisher.ADVERTISEMENT_KEY, 1L)
                .build();
        session.setMetadata(ad);
        assertSame(ad, current());
    }

    @Test public void oversizeCandidateMetadataIsRejectedWithoutModifyingHostMetadata() {
        MediaMetadata host = metadata(song.trackUri);
        session.setMetadata(host);
        start();
        parcelBytes.set(600 * 1024);
        jobs.remove().run();
        assertSame(host, current());
        assertFalse(current().containsKey("lyricInfo"));
    }

    @Test public void aReadyTimelineSurvivesArtworkRefreshWithoutAnExtraWrite() {
        start();
        jobs.remove().run();
        session.setMetadata(metadata(song.trackUri));
        String original = current().getString("lyricInfo");
        assertNotNull(original);
        session.setMetadata(new MediaMetadata.Builder(metadata(song.trackUri))
                .putString("cover", "new").build());
        assertEquals("new", current().getString("cover"));
        assertEquals(original, current().getString("lyricInfo"));
        assertEquals(2, session.writes);
    }

    @Test public void progressOnlyUpdatesDoNotResendTheTimeline() {
        session.setMetadata(metadata(song.trackUri));
        start();
        jobs.remove().run();
        publisher.onSessionChanged(song);
        LyricsDocument same = document();
        publisher.onDocumentChanged(song, same);
        jobs.remove().run();
        assertEquals(2, session.writes);
    }

    @Test public void lateLyricsNeverOverwriteTheNextTrackEvenWithIdenticalTitleAndArtist() {
        session.setMetadata(metadata(song.trackUri));
        start();
        MediaMetadata other = metadata("spotify:track:def");
        session.setMetadata(other);
        jobs.remove().run();
        assertSame(other, current());
    }

    @Test public void aPreviousVisitCannotPublishAfterReturningToTheSameUri() {
        session.setMetadata(metadata(song.trackUri));
        start();
        publisher.onSessionChanged(snapshot("spotify:track:def", 2));
        publisher.onSessionChanged(snapshot(song.trackUri, 3));
        jobs.remove().run();
        publisher.onDocumentChanged(song, document());
        assertTrue(jobs.isEmpty());
        assertFalse(current().containsKey("lyricInfo"));
    }

    @Test public void aLateOffsetJobCannotUndoTheLatestSetting() {
        session.setMetadata(metadata(song.trackUri));
        start();
        settings.put(Settings.SYNC_OFFSET_MS, -500);
        jobs.removeLast().run();
        jobs.removeFirst().run();
        assertEquals("[00:01.750]Sample text", info().get("lyric").getAsString());
    }

    @Test public void withdrawingAProviderClearsWithRealTrackIdentityAndAllowsAReplacement() {
        session.setMetadata(metadata(song.trackUri));
        start();
        jobs.remove().run();
        publisher.onDocumentChanged(song, null);
        assertTrue(info().get("noLyric").getAsBoolean());
        assertEquals("withdrawn", info().get("noLyricReason").getAsString());
        assertEquals(song.trackUri, info().get("songId").getAsString());
        assertEquals("Sample", info().get("songName").getAsString());
        assertEquals("Artist", info().get("artist").getAsString());
        assertEquals(0, info().get("lyricType").getAsInt());
        assertEquals(" ", info().get("lyric").getAsString());
        assertFalse(current().containsKey("oplus.media.config"));
        publisher.onDocumentChanged(song, document());
        jobs.remove().run();
        assertTrue(info().has("lyric"));
        assertFalse(info().get("noLyric").getAsBoolean());
    }

    @Test public void disablingClearsOnceAndRejectsAnInFlightUpdate() {
        session.setMetadata(metadata(song.trackUri));
        start();
        jobs.remove().run();
        settings.put(Settings.SYNC_OFFSET_MS, 200);
        settings.put(Settings.COLOROS_LYRICS, false);
        jobs.remove().run();
        assertTrue(info().get("noLyric").getAsBoolean());
        assertEquals(" ", info().get("lyric").getAsString());
        assertEquals(song.trackUri, info().get("songId").getAsString());
        MediaMetadata clean = metadata(song.trackUri);
        session.setMetadata(clean);
        assertSame(clean, current());
    }

    @Test public void aPlayerSuppliedLyricIsNeverOverwrittenOrCleared() {
        MediaMetadata host = new MediaMetadata.Builder(metadata(song.trackUri))
                .putString("lyricInfo", "native").build();
        session.setMetadata(host);
        start();
        jobs.remove().run();
        settings.put(Settings.COLOROS_LYRICS, false);
        assertSame(host, current());
    }

    @Test public void aCopiedTimelineCanStillBeWithdrawnWithoutRevertingTheCover() {
        session.setMetadata(metadata(song.trackUri));
        start();
        jobs.remove().run();
        session.setMetadata(new MediaMetadata.Builder(current()).putString("cover", "replacement").build());
        settings.put(Settings.COLOROS_LYRICS, false);
        assertEquals("replacement", current().getString("cover"));
        assertTrue(info().get("noLyric").getAsBoolean());
        assertEquals("withdrawn", info().get("noLyricReason").getAsString());
    }

    @Test public void aCopiedTimelineDoesNotFollowThePlayerToAnotherTrack() {
        session.setMetadata(metadata(song.trackUri));
        start();
        jobs.remove().run();
        session.setMetadata(new MediaMetadata.Builder(current())
                .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, "spotify:track:other").build());
        assertFalse(current().containsKey("lyricInfo"));
        assertFalse(current().containsKey("oplus.media.config"));
    }

    @Test public void anUnrelatedSessionCannotPreventRemovingThePublishedLyrics() {
        session.setMetadata(metadata(song.trackUri));
        start();
        jobs.remove().run();
        MediaSession other = new MediaSession(publisher::beforeMetadata);
        MediaMetadata ad = metadata("spotify:ad:ad1");
        other.setMetadata(ad);
        settings.put(Settings.COLOROS_LYRICS, false);
        assertSame(ad, other.getController().getMetadata());
        assertTrue(info().get("noLyric").getAsBoolean());
    }

    @Test public void aMissingIdRequiresBothArtistAndTitle() {
        start();
        jobs.remove().run();
        MediaMetadata different = new MediaMetadata.Builder(metadata(null))
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Other").build();
        session.setMetadata(different);
        assertSame(different, current());
        session.setMetadata(metadata(null));
        assertEquals(song.trackUri, info().get("songId").getAsString());
    }

    @Test public void anEpisodeNeverGetsMusicLyricsEvenWithTheSameBareId() {
        settings.put(Settings.COLOROS_LYRICS, true);
        publisher.start();
        LyricsSessionManager.Snapshot episode = snapshot("spotify:episode:abc", 1);
        session.setMetadata(metadata("abc"));
        publisher.onSessionChanged(episode);
        publisher.onDocumentChanged(episode, document());
        assertTrue(jobs.isEmpty());
        assertFalse(current().containsKey("lyricInfo"));
    }

    @Test public void anExistingVendorConfigurationIsPreserved() {
        session.setMetadata(new MediaMetadata.Builder(metadata(song.trackUri))
                .putString("oplus.media.config", "player-specific").build());
        start();
        jobs.remove().run();
        assertEquals("player-specific", current().getString("oplus.media.config"));
    }
}
