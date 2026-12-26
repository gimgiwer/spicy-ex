package com.eza.spicyex.hooks;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.Rating;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;

import com.eza.spicyex.Settings;
import com.eza.spicyex.SpotifyTrack;
import com.eza.spicyex.lyrics.ChineseCharacterForm;
import com.eza.spicyex.lyrics.ColorOsLyrics;
import com.eza.spicyex.lyrics.LyricUtils;
import com.eza.spicyex.lyrics.LyricsDocument;
import com.eza.spicyex.settings.SettingsStore;
import com.eza.spicyex.settings.SpotifyPlusConfig;
import com.eza.spicyex.xposed.platform.XpHooks;
import com.eza.spicyex.xposed.platform.XpLog;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/** Publishes a whole timeline. ColorOS follows the existing session's position, pause and seek. */
final class ColorOsLyricsPublisher implements LyricsSessionManager.Listener {
    static final String INFO = "lyricInfo";
    static final String CONFIG = "oplus.media.config";
    static final String ADVERTISEMENT_KEY = "android.media.metadata.ADVERTISEMENT";
    private static final String DOWNLOAD_STATUS_KEY = "android.media.metadata.DOWNLOAD_STATUS";

    private static final String[] ARTWORK_URI_KEYS = {
            MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI
    };
    private static final String[] ARTWORK_BITMAP_KEYS = {
            MediaMetadata.METADATA_KEY_ART,
            MediaMetadata.METADATA_KEY_ALBUM_ART,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON
    };
    private static final String[] TEXT_KEYS = {
            MediaMetadata.METADATA_KEY_MEDIA_ID,
            MediaMetadata.METADATA_KEY_TITLE,
            MediaMetadata.METADATA_KEY_ARTIST,
            MediaMetadata.METADATA_KEY_ALBUM,
            MediaMetadata.METADATA_KEY_AUTHOR,
            MediaMetadata.METADATA_KEY_WRITER,
            MediaMetadata.METADATA_KEY_COMPOSER,
            MediaMetadata.METADATA_KEY_COMPILATION,
            MediaMetadata.METADATA_KEY_DATE,
            MediaMetadata.METADATA_KEY_GENRE,
            MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
            MediaMetadata.METADATA_KEY_DISPLAY_TITLE,
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
            MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION,
            MediaMetadata.METADATA_KEY_MEDIA_URI
    };
    private static final String[] LONG_KEYS = {
            MediaMetadata.METADATA_KEY_DURATION,
            MediaMetadata.METADATA_KEY_YEAR,
            MediaMetadata.METADATA_KEY_TRACK_NUMBER,
            MediaMetadata.METADATA_KEY_NUM_TRACKS,
            MediaMetadata.METADATA_KEY_DISC_NUMBER,
            MediaMetadata.METADATA_KEY_BT_FOLDER_TYPE,
            ADVERTISEMENT_KEY,
            DOWNLOAD_STATUS_KEY
    };
    private static final String[] RATING_KEYS = {
            MediaMetadata.METADATA_KEY_USER_RATING,
            MediaMetadata.METADATA_KEY_RATING
    };
    private static final Set<String> KNOWN_KEYS = buildKnownKeys();

    private final LyricsSessionManager manager;
    private final Executor worker;
    private final ToIntFunction<MediaMetadata> parcelSizer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SettingsStore settings;
    private final SharedPreferences preferences;
    private LyricsSessionManager.SessionSubscription subscription;
    private LyricsSessionManager.PollingDemandLease demand;
    private LyricsSessionManager.Snapshot snapshot;
    private LyricsDocument document;
    private int revision;
    private boolean enabled;

    // Track per-session ownership, tag, active flag and playback state so Cast/inactive/ad
    // sessions are skipped without displacing the real playback session.
    private final WeakHashMap<MediaSession, SessionState> sessions = new WeakHashMap<>();
    private MediaMetadata writing;
    private SpotifyTrack song;
    private long songGeneration;
    private String payload;

    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs, key) -> {
        if (key == null || Settings.COLOROS_LYRICS.key.equals(key)) main.post(this::readEnabled);
        if (Settings.SYNC_OFFSET_MS.key.equals(key) || Settings.CHINESE_CHARACTER_FORM.key.equals(key)) {
            main.post(this::refresh);
        }
    };

    static void install(Context context, LyricsSessionManager manager) {
        if (!ColorOsLyrics.supportedDevice()) return;
        ColorOsLyricsPublisher publisher = new ColorOsLyricsPublisher(
                context, manager, NativeRuntime.LYRICS_IO, ColorOsLyricsPublisher::measureParcelBytes);
        for (Constructor<?> ctor : MediaSession.class.getDeclaredConstructors()) {
            String id = "coloros:MediaSession#<init>" + parameterSignature(ctor.getParameterTypes());
            try {
                XpHooks.hookAfter(ctor, id, param -> {
                    if (param.thisObject instanceof MediaSession) {
                        publisher.onSessionConstructed((MediaSession) param.thisObject, constructorTag(param.args));
                    }
                });
            } catch (Throwable t) {
                XpLog.log("[SpicyEX] ColorOS hook failed id=" + id + " error=" + t.getClass().getSimpleName());
            }
        }
        XpHooks.findAfter(MediaSession.class, "setActive", "coloros:MediaSession#setActive", param -> {
            if (param.thisObject instanceof MediaSession && param.args.length > 0
                    && param.args[0] instanceof Boolean) {
                publisher.onSessionActive((MediaSession) param.thisObject, (Boolean) param.args[0]);
            }
        }, boolean.class);
        XpHooks.findAfter(MediaSession.class, "setPlaybackState", "coloros:MediaSession#setPlaybackState", param -> {
            if (param.thisObject instanceof MediaSession) {
                PlaybackState state = param.args.length > 0 && param.args[0] instanceof PlaybackState
                        ? (PlaybackState) param.args[0] : null;
                publisher.onPlaybackState((MediaSession) param.thisObject, state);
            }
        }, PlaybackState.class);
        XpHooks.findBefore(MediaSession.class, "setMetadata", "coloros:MediaSession#setMetadata", param -> {
            if (param.thisObject instanceof MediaSession) {
                MediaMetadata incoming = param.args.length > 0 && param.args[0] instanceof MediaMetadata
                        ? (MediaMetadata) param.args[0] : null;
                param.args[0] = publisher.beforeMetadata((MediaSession) param.thisObject, incoming);
            }
        }, MediaMetadata.class);
        publisher.start();
    }

    ColorOsLyricsPublisher(Context context, LyricsSessionManager manager, Executor worker,
                           ToIntFunction<MediaMetadata> parcelSizer) {
        this.manager = manager;
        this.worker = worker;
        this.parcelSizer = parcelSizer;
        settings = new SettingsStore(context);
        preferences = context.getSharedPreferences(SpotifyPlusConfig.PREFS_NAME, Context.MODE_PRIVATE);
    }

    void start() {
        preferences.registerOnSharedPreferenceChangeListener(listener);
        readEnabled();
    }

    private void readEnabled() {
        boolean next = settings.get(Settings.COLOROS_LYRICS);
        if (enabled == next) return;
        enabled = next;
        if (enabled) {
            subscription = manager.subscribe(this);
            demand = manager.acquirePollingDemand();
            XpLog.log("[SpicyEX] ColorOS publisher enabled");
        } else {
            if (subscription != null) subscription.close();
            if (demand != null) demand.close();
            subscription = null;
            demand = null;
            snapshot = null;
            document = null;
            XpLog.log("[SpicyEX] ColorOS publisher disabled");
            refresh();
        }
    }

    synchronized void onSessionConstructed(MediaSession owner, String tag) {
        if (owner == null) return;
        SessionState state = ensureState(owner);
        String nextTag = LyricUtils.safe(tag);
        if (nextTag.equals(state.tag)) return;
        state.tag = nextTag;
        if (isCastSessionTag(state.tag)) {
            XpLog.log("[SpicyEX] ColorOS skip session reason=cast");
        }
    }

    synchronized void onSessionActive(MediaSession owner, boolean active) {
        if (owner == null) return;
        SessionState state = ensureState(owner);
        boolean changed = state.active == null || state.active != active;
        state.active = active;
        if (changed && needsReconcile(state)) {
            main.post(() -> reconcileSession(owner));
        }
    }

    synchronized void onPlaybackState(MediaSession owner, PlaybackState playbackState) {
        if (owner == null) return;
        SessionState state = ensureState(owner);
        int nextState = playbackState == null ? PlaybackState.STATE_NONE : playbackState.getState();
        boolean wasValid = state.playbackState != null && isPlaybackStateValid(state.playbackState);
        boolean changed = state.playbackState == null || wasValid != isPlaybackStateValid(nextState);
        state.playbackState = nextState;
        if (changed && needsReconcile(state)) {
            main.post(() -> reconcileSession(owner));
        }
    }

    private boolean needsReconcile(SessionState state) {
        if (state.injected) return true;
        if (payload == null || isCastSessionTag(state.tag)) return false;
        return (state.active == null || state.active)
                && (state.playbackState == null || isPlaybackStateValid(state.playbackState));
    }

    synchronized void reconcileSession(MediaSession owner) {
        if (owner == null) return;
        SessionState state = sessions.get(owner);
        if (state == null || !needsReconcile(state)) return;
        applySessionMetadata(owner, state);
    }

    @Override public void onSessionChanged(LyricsSessionManager.Snapshot next) {
        if (!enabled) return;
        boolean changed = snapshot == null || snapshot.generation != next.generation
                || !snapshot.trackUri.equals(next.trackUri);
        snapshot = next;
        if (changed) {
            document = null;
            refresh();
        }
    }

    @Override public void onDocumentChanged(LyricsSessionManager.Snapshot next, LyricsDocument value) {
        if (!enabled || snapshot == null || snapshot.generation != next.generation
                || !snapshot.trackUri.equals(next.trackUri)) return;
        document = value;
        refresh();
    }

    private void refresh() {
        int request = ++revision;
        SpotifyTrack track = snapshot == null ? null : snapshot.track;
        long generation = snapshot == null ? 0L : snapshot.generation;
        LyricsDocument source = document;
        if (source == null || !SpotifyCollectionAction.isSong(track) || !track.uri.equals(snapshot.trackUri)) {
            publish(null, 0L, null);
            return;
        }
        int offset = settings.get(Settings.SYNC_OFFSET_MS);
        ChineseCharacterForm form = ChineseCharacterForm.fromSetting(settings.get(Settings.CHINESE_CHARACTER_FORM));
        MediaMetadata base = findCandidateMetadata(track);
        Predicate<String> fits = json -> fitsParcelBudget(base, json);
        worker.execute(() -> {
            String json;
            try {
                json = ColorOsLyrics.encode(track, source, offset, form, generation, fits);
            } catch (RuntimeException error) {
                XpLog.log("[SpicyEX] ColorOS encode failed track=" + track.uri
                        + " error=" + error.getClass().getSimpleName());
                json = null;
            }
            if (json == null) {
                XpLog.log("[SpicyEX] ColorOS encode skipped track=" + track.uri + " reason=unsynced_or_oversize");
            }
            String result = json;
            main.post(() -> {
                if (revision == request) publish(track, generation, result);
            });
        });
    }

    private synchronized MediaMetadata findCandidateMetadata(SpotifyTrack track) {
        for (MediaSession owner : new ArrayList<>(sessions.keySet())) {
            MediaMetadata live = readMetadata(owner);
            if (live != null && matches(track, live)) return live;
        }
        return null;
    }

    private MediaMetadata readMetadata(MediaSession owner) {
        try {
            MediaController controller = owner.getController();
            return controller == null ? null : controller.getMetadata();
        } catch (RuntimeException unavailable) {
            sessions.remove(owner);
            XpLog.log("[SpicyEX] ColorOS metadata read failed: " + unavailable.getClass().getSimpleName());
            return null;
        }
    }

    private boolean fitsParcelBudget(MediaMetadata base, String json) {
        if (json == null) return false;
        // Android Parcel encodes Strings as UTF-16 (2 bytes per char plus header/padding).
        if (base == null) return json.length() * 2L <= ColorOsLyrics.MAX_METADATA_PARCEL_BYTES;
        try {
            MediaMetadata candidate = withLyricPayload(base, json);
            return parcelSizer.applyAsInt(candidate) <= ColorOsLyrics.MAX_METADATA_PARCEL_BYTES;
        } catch (RuntimeException error) {
            XpLog.log("[SpicyEX] ColorOS parcel size check failed: " + error.getClass().getSimpleName());
            return false;
        }
    }

    private static boolean matches(SpotifyTrack track, MediaMetadata metadata) {
        if (track == null || metadata == null) return false;
        String id = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        if (!LyricUtils.isBlank(id)) return SpotifyCollectionAction.sameTrackUri(track.uri, id);
        return !LyricUtils.isBlank(track.title) && !LyricUtils.isBlank(track.artist)
                && track.title.equals(metadata.getString(MediaMetadata.METADATA_KEY_TITLE))
                && track.artist.equals(metadata.getString(MediaMetadata.METADATA_KEY_ARTIST));
    }

    static boolean isCastSessionTag(String tag) {
        return tag != null && tag.toLowerCase(Locale.ROOT).contains("cast");
    }

    static boolean isPlaybackStateValid(int state) {
        return state == PlaybackState.STATE_PLAYING
                || state == PlaybackState.STATE_PAUSED
                || state == PlaybackState.STATE_BUFFERING
                || state == PlaybackState.STATE_CONNECTING
                || state == PlaybackState.STATE_FAST_FORWARDING
                || state == PlaybackState.STATE_REWINDING
                || state == PlaybackState.STATE_SKIPPING_TO_NEXT
                || state == PlaybackState.STATE_SKIPPING_TO_PREVIOUS
                || state == PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM;
    }

    @SuppressLint("WrongConstant") // android.media.metadata.ADVERTISEMENT is a MediaCompat/Spotify key.
    static boolean isAdvertisement(MediaMetadata metadata) {
        return metadata != null && metadata.getLong(ADVERTISEMENT_KEY) != 0L;
    }

    private static boolean isForeignLyric(MediaMetadata metadata, String expectedInfo) {
        if (metadata == null || !metadata.containsKey(INFO)) return false;
        String info = metadata.getString(INFO);
        if (info == null) return true;
        if (ColorOsLyrics.isWithdrawnPayload(info)) return false;
        return !Objects.equals(expectedInfo, info) && !ColorOsLyrics.isOwnPayload(info);
    }

    private static String parameterSignature(Class<?>[] types) {
        StringBuilder out = new StringBuilder("(");
        for (int i = 0; i < types.length; i++) {
            if (i > 0) out.append(',');
            out.append(types[i].getSimpleName());
        }
        return out.append(')').toString();
    }

    private static String constructorTag(Object[] args) {
        if (args == null) return "";
        for (Object arg : args) {
            if (arg instanceof String) return (String) arg;
        }
        return "";
    }

    private SessionState ensureState(MediaSession owner) {
        SessionState state = sessions.get(owner);
        if (state == null) {
            state = new SessionState();
            sessions.put(owner, state);
        }
        return state;
    }

    private String rejectReason(MediaSession owner, SessionState state, MediaMetadata metadata) {
        if (isCastSessionTag(state.tag)) return "cast";
        if (isAdvertisement(metadata)) return "ad";
        boolean active = state.active != null ? state.active : queryActive(owner);
        if (!active) return "inactive";
        int playbackState = state.playbackState != null ? state.playbackState : queryPlaybackState(owner);
        if (!isPlaybackStateValid(playbackState)) return "state:" + playbackState;
        return null;
    }

    private static boolean queryActive(MediaSession owner) {
        try {
            return owner.isActive();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static int queryPlaybackState(MediaSession owner) {
        try {
            MediaController controller = owner.getController();
            PlaybackState state = controller == null ? null : controller.getPlaybackState();
            return state == null ? PlaybackState.STATE_NONE : state.getState();
        } catch (RuntimeException ignored) {
            return PlaybackState.STATE_NONE;
        }
    }

    @SuppressLint("WrongConstant") // The Android SDK does not list the two ColorOS metadata keys.
    synchronized MediaMetadata beforeMetadata(MediaSession owner, MediaMetadata incoming) {
        if (incoming != null && incoming == writing) return incoming;
        if (incoming == null) {
            // Preserve state.tag (e.g. Cast) across null metadata resets.
            SessionState state = sessions.get(owner);
            if (state != null) state.clearInjection();
            return null;
        }
        SessionState state = ensureState(owner);
        boolean wasInjected = state.injected;
        boolean hadConfig = state.hadOriginalConfig;
        String incomingInfo = incoming.getString(INFO);
        if (incoming.containsKey(INFO) && !ColorOsLyrics.isWithdrawnPayload(incomingInfo)) {
            if (isForeignLyric(incoming, payload)) {
                state.clearInjection();
                logSkip(state, "foreign-lyric");
                return incoming;
            }
            String reject = rejectReason(owner, state, incoming);
            if (reject == null && payload != null && matches(song, incoming)
                    && Objects.equals(payload, incomingInfo)) {
                if (!wasInjected) state.markInjected(incoming.containsKey(CONFIG));
                return incoming;
            }
            state.clearInjection();
            try {
                if (reject != null && matches(song, incoming) && Objects.equals(payload, incomingInfo)) {
                    return clearMetadata(incoming, hadConfig, song, songGeneration, reject);
                }
                logSkip(state, reject == null ? "track-changed" : reject);
                return copyMetadata(incoming, true, hadConfig).build();
            } catch (RuntimeException error) {
                logSkip(state, "copy-error:" + error.getClass().getSimpleName());
                return incoming;
            }
        }
        if (payload != null && matches(song, incoming)) {
            String reject = rejectReason(owner, state, incoming);
            if (reject != null) {
                if (wasInjected) {
                    state.clearInjection();
                    return safeClear(incoming, hadConfig, song, songGeneration, reject, state);
                }
                logSkip(state, reject);
                return incoming;
            }
            try {
                MediaMetadata candidate = withLyricPayload(incoming, payload);
                int bytes = parcelSizer.applyAsInt(candidate);
                if (bytes > ColorOsLyrics.MAX_METADATA_PARCEL_BYTES) {
                    logSkip(state, "oversize:" + bytes);
                    return incoming;
                }
                if (!wasInjected) state.markInjected(incoming.containsKey(CONFIG));
                state.lastSkipReason = null;
                return candidate;
            } catch (RuntimeException error) {
                logSkip(state, "copy-error:" + error.getClass().getSimpleName());
                return incoming;
            }
        }
        if (wasInjected) {
            state.clearInjection();
            return safeClear(incoming, hadConfig, song, songGeneration, "withdrawn", state);
        }
        return incoming;
    }

    private static MediaMetadata safeClear(MediaMetadata incoming, boolean keepConfig,
                                           SpotifyTrack track, long generation, String reason,
                                           SessionState state) {
        try {
            return clearMetadata(incoming, keepConfig, track, generation, reason);
        } catch (RuntimeException error) {
            logSkip(state, "clear-error:" + error.getClass().getSimpleName());
            return incoming;
        }
    }

    private static MediaMetadata clearMetadata(MediaMetadata incoming, boolean keepConfig,
                                               SpotifyTrack track, long generation, String reason) {
        String clear = ColorOsLyrics.encodeClear(
                track,
                incoming.getString(MediaMetadata.METADATA_KEY_TITLE),
                incoming.getString(MediaMetadata.METADATA_KEY_ARTIST),
                incoming.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
                generation);
        XpLog.log("[SpicyEX] ColorOS clear track=" + safeTrackId(track, incoming) + " reason=" + reason);
        return copyMetadata(incoming, true, keepConfig).putString(INFO, clear).build();
    }

    private static void logSkip(SessionState state, String reason) {
        if (Objects.equals(state.lastSkipReason, reason)) return;
        state.lastSkipReason = reason;
        XpLog.log("[SpicyEX] ColorOS skip session reason=" + reason);
    }

    private static String safeTrackId(SpotifyTrack track, MediaMetadata incoming) {
        if (track != null && !LyricUtils.isBlank(track.uri)) return track.uri;
        String id = incoming == null ? null : incoming.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        return LyricUtils.isBlank(id) ? "unknown" : id;
    }

    private synchronized void publish(SpotifyTrack track, long generation, String json) {
        if (Objects.equals(payload, json)) return;
        SpotifyTrack previousSong = song;
        long previousGeneration = songGeneration;
        String previousPayload = payload;
        song = json == null ? null : track;
        songGeneration = json == null ? 0L : generation;
        payload = json;
        if (json != null) {
            XpLog.log("[SpicyEX] ColorOS publish track=" + safeTrackId(track, null)
                    + " gen=" + generation + " lanes=" + ColorOsLyrics.describeLanes(json)
                    + " bytes=" + json.getBytes(StandardCharsets.UTF_8).length);
        } else if (previousPayload != null) {
            XpLog.log("[SpicyEX] ColorOS withdraw track=" + safeTrackId(previousSong, null)
                    + " gen=" + previousGeneration);
        }
        for (MediaSession owner : new ArrayList<>(sessions.keySet())) {
            SessionState state = sessions.get(owner);
            if (state == null || (!state.injected && json == null)) continue;
            if (json == null) {
                withdrawSession(owner, state, previousSong, previousGeneration, previousPayload);
            } else {
                applySessionMetadata(owner, state);
            }
        }
    }

    private void withdrawSession(MediaSession owner, SessionState state, SpotifyTrack previousSong,
                                 long previousGeneration, String previousPayload) {
        MediaMetadata current = readMetadata(owner);
        if (current == null) {
            state.clearInjection();
            return;
        }
        if (isForeignLyric(current, previousPayload)) {
            state.clearInjection();
            logSkip(state, "foreign-lyric");
            return;
        }
        boolean keepConfig = state.hadOriginalConfig;
        state.clearInjection();
        MediaMetadata result = safeClear(current, keepConfig, previousSong, previousGeneration, "withdrawn", state);
        if (result == current) return;
        writeSessionMetadata(owner, result);
    }

    private void applySessionMetadata(MediaSession owner, SessionState state) {
        MediaMetadata current = readMetadata(owner);
        if (current == null) {
            state.clearInjection();
            return;
        }
        MediaMetadata result = beforeMetadata(owner, current);
        if (result == current) return;
        writeSessionMetadata(owner, result);
    }

    private void writeSessionMetadata(MediaSession owner, MediaMetadata result) {
        try {
            writing = result;
            owner.setMetadata(result);
        } catch (RuntimeException unavailable) {
            sessions.remove(owner);
            XpLog.log("[SpicyEX] ColorOS metadata update failed: " + unavailable.getClass().getSimpleName());
        } finally {
            writing = null;
        }
    }

    @SuppressLint("WrongConstant") // lyricInfo and oplus.media.config belong to ColorOS.
    private static MediaMetadata withLyricPayload(MediaMetadata incoming, String json) {
        MediaMetadata.Builder builder = copyMetadata(incoming, false, true);
        builder.putString(INFO, json);
        if (!incoming.containsKey(CONFIG)) builder.putString(CONFIG, "1");
        return builder.build();
    }

    /**
     * Type-safe manual copy instead of {@code new MediaMetadata.Builder(existing)} (which can
     * collapse bitmap state on affected ColorOS builds) and without Bundle reflection.
     */
    @SuppressLint("WrongConstant") // Preserves unknown vendor/host keys including oplus.media.config.
    static MediaMetadata.Builder copyMetadata(MediaMetadata source, boolean stripInjected, boolean keepOriginalConfig) {
        MediaMetadata.Builder target = new MediaMetadata.Builder();
        if (source == null) return target;

        boolean hasArtworkUri = false;
        for (String key : ARTWORK_URI_KEYS) {
            String uri = source.getString(key);
            if (!LyricUtils.isBlank(uri)) {
                hasArtworkUri = true;
                target.putString(key, uri);
            }
        }
        for (String key : TEXT_KEYS) {
            CharSequence value = source.getText(key);
            if (value != null) target.putText(key, value);
        }
        for (String key : LONG_KEYS) {
            if (source.containsKey(key)) target.putLong(key, source.getLong(key));
        }
        for (String key : RATING_KEYS) {
            Rating value = source.getRating(key);
            if (value != null) target.putRating(key, value);
        }
        for (String key : ARTWORK_BITMAP_KEYS) {
            Bitmap bitmap = source.getBitmap(key);
            if (bitmap == null || bitmap.isRecycled()) continue;
            // Skip <=1x1 placeholders on a fresh Builder instead of writing a null Bundle entry.
            if (hasArtworkUri && bitmap.getWidth() <= 1 && bitmap.getHeight() <= 1) continue;
            target.putBitmap(key, bitmap);
        }

        // Handle oplus.media.config directly to avoid full-bitmap Parcel copies on the common path.
        boolean keepConfig = !stripInjected || keepOriginalConfig;
        if (keepConfig && source.containsKey(CONFIG)) {
            String config = source.getString(CONFIG);
            if (config != null) target.putString(CONFIG, config);
        }

        Set<String> extraKeys = new HashSet<>();
        for (String key : source.keySet()) {
            if (KNOWN_KEYS.contains(key) || INFO.equals(key) || CONFIG.equals(key)) continue;
            extraKeys.add(key);
        }
        if (!extraKeys.isEmpty()) copyExtraKeys(source, target, extraKeys);
        return target;
    }

    @SuppressLint("WrongConstant") // Copies unknown host keys preserving exact runtime type.
    @SuppressWarnings("deprecation") // Bundle.get avoids typeWarning logs and 0L corruption.
    private static void copyExtraKeys(MediaMetadata source, MediaMetadata.Builder target, Set<String> keys) {
        Parcel parcel = null;
        try {
            parcel = Parcel.obtain();
            source.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            Bundle raw = parcel.readBundle(MediaMetadata.class.getClassLoader());
            if (raw != null) {
                // Keep raw.get inside try/catch: app-defined Parcelables trigger BadParcelableException on unparcel.
                for (String key : keys) {
                    Object value = raw.get(key);
                    if (value instanceof String) {
                        target.putString(key, (String) value);
                    } else if (value instanceof CharSequence) {
                        target.putText(key, (CharSequence) value);
                    } else if (value instanceof Long) {
                        target.putLong(key, (Long) value);
                    } else if (value instanceof Bitmap) {
                        Bitmap bitmap = (Bitmap) value;
                        if (!bitmap.isRecycled()) target.putBitmap(key, bitmap);
                    } else if (value instanceof Rating) {
                        target.putRating(key, (Rating) value);
                    }
                }
                return;
            }
        } catch (RuntimeException unavailable) {
            // Fall through to safe public getters (e.g., JVM unit tests or app Parcelable in Bundle).
        } finally {
            if (parcel != null) parcel.recycle();
        }
        for (String key : keys) {
            CharSequence text = source.getText(key);
            if (text != null) {
                target.putText(key, text);
                continue;
            }
            Bitmap bitmap = source.getBitmap(key);
            if (bitmap != null && !bitmap.isRecycled()) {
                target.putBitmap(key, bitmap);
                continue;
            }
            Rating rating = source.getRating(key);
            if (rating != null) target.putRating(key, rating);
        }
    }

    private static Set<String> buildKnownKeys() {
        Set<String> keys = new HashSet<>();
        keys.addAll(Arrays.asList(TEXT_KEYS));
        keys.addAll(Arrays.asList(LONG_KEYS));
        keys.addAll(Arrays.asList(RATING_KEYS));
        keys.addAll(Arrays.asList(ARTWORK_BITMAP_KEYS));
        keys.addAll(Arrays.asList(ARTWORK_URI_KEYS));
        return keys;
    }

    private static int measureParcelBytes(MediaMetadata metadata) {
        Parcel parcel = Parcel.obtain();
        try {
            metadata.writeToParcel(parcel, 0);
            return parcel.dataSize();
        } finally {
            parcel.recycle();
        }
    }

    private static final class SessionState {
        String tag = "";
        // Avoid retaining a full MediaMetadata (and its artwork Bitmaps) across the session lifetime.
        boolean injected;
        boolean hadOriginalConfig;
        Boolean active;
        Integer playbackState;
        String lastSkipReason;

        void markInjected(boolean hadConfig) {
            injected = true;
            hadOriginalConfig = hadConfig;
        }

        void clearInjection() {
            injected = false;
            hadOriginalConfig = false;
        }
    }
}
