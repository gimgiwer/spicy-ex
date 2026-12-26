package android.media;

import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Parcel;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** In-memory metadata stub for JVM unit tests. */
public final class MediaMetadata {
    public static final String METADATA_KEY_MEDIA_ID = "android.media.metadata.MEDIA_ID";
    public static final String METADATA_KEY_TITLE = "android.media.metadata.TITLE";
    public static final String METADATA_KEY_ARTIST = "android.media.metadata.ARTIST";
    public static final String METADATA_KEY_ALBUM = "android.media.metadata.ALBUM";
    public static final String METADATA_KEY_AUTHOR = "android.media.metadata.AUTHOR";
    public static final String METADATA_KEY_WRITER = "android.media.metadata.WRITER";
    public static final String METADATA_KEY_COMPOSER = "android.media.metadata.COMPOSER";
    public static final String METADATA_KEY_COMPILATION = "android.media.metadata.COMPILATION";
    public static final String METADATA_KEY_DATE = "android.media.metadata.DATE";
    public static final String METADATA_KEY_GENRE = "android.media.metadata.GENRE";
    public static final String METADATA_KEY_ALBUM_ARTIST = "android.media.metadata.ALBUM_ARTIST";
    public static final String METADATA_KEY_ART_URI = "android.media.metadata.ART_URI";
    public static final String METADATA_KEY_ALBUM_ART_URI = "android.media.metadata.ALBUM_ART_URI";
    public static final String METADATA_KEY_DISPLAY_TITLE = "android.media.metadata.DISPLAY_TITLE";
    public static final String METADATA_KEY_DISPLAY_SUBTITLE = "android.media.metadata.DISPLAY_SUBTITLE";
    public static final String METADATA_KEY_DISPLAY_DESCRIPTION = "android.media.metadata.DISPLAY_DESCRIPTION";
    public static final String METADATA_KEY_DISPLAY_ICON_URI = "android.media.metadata.DISPLAY_ICON_URI";
    public static final String METADATA_KEY_MEDIA_URI = "android.media.metadata.MEDIA_URI";
    public static final String METADATA_KEY_DURATION = "android.media.metadata.DURATION";
    public static final String METADATA_KEY_YEAR = "android.media.metadata.YEAR";
    public static final String METADATA_KEY_TRACK_NUMBER = "android.media.metadata.TRACK_NUMBER";
    public static final String METADATA_KEY_NUM_TRACKS = "android.media.metadata.NUM_TRACKS";
    public static final String METADATA_KEY_DISC_NUMBER = "android.media.metadata.DISC_NUMBER";
    public static final String METADATA_KEY_BT_FOLDER_TYPE = "android.media.metadata.BT_FOLDER_TYPE";
    public static final String METADATA_KEY_ADVERTISEMENT = "android.media.metadata.ADVERTISEMENT";
    public static final String METADATA_KEY_DOWNLOAD_STATUS = "android.media.metadata.DOWNLOAD_STATUS";
    public static final String METADATA_KEY_ART = "android.media.metadata.ART";
    public static final String METADATA_KEY_ALBUM_ART = "android.media.metadata.ALBUM_ART";
    public static final String METADATA_KEY_DISPLAY_ICON = "android.media.metadata.DISPLAY_ICON";
    public static final String METADATA_KEY_USER_RATING = "android.media.metadata.USER_RATING";
    public static final String METADATA_KEY_RATING = "android.media.metadata.RATING";

    private final Bundle values;
    private final Map<String, Object> objects;

    private MediaMetadata(Bundle values, Map<String, Object> objects) {
        this.values = new Bundle(values);
        this.objects = new HashMap<>(objects);
    }

    public String getString(String key) {
        CharSequence text = getText(key);
        return text == null ? null : text.toString();
    }

    public CharSequence getText(String key) {
        String value = values.getString(key);
        if (value != null) return value;
        Object obj = objects.get(key);
        return obj instanceof CharSequence ? (CharSequence) obj : null;
    }

    public long getLong(String key) {
        return values.getLong(key, 0L);
    }

    public Bitmap getBitmap(String key) {
        Object obj = objects.get(key);
        return obj instanceof Bitmap ? (Bitmap) obj : null;
    }

    public Rating getRating(String key) {
        Object obj = objects.get(key);
        return obj instanceof Rating ? (Rating) obj : null;
    }

    public boolean containsKey(String key) {
        return values.containsKey(key) || objects.containsKey(key);
    }

    public Set<String> keySet() {
        Set<String> keys = new HashSet<>(values.keySet());
        keys.addAll(objects.keySet());
        return keys;
    }

    public void writeToParcel(Parcel dest, int flags) {
        throw new UnsupportedOperationException("Parcel is stubbed in JVM tests");
    }

    public static final class Builder {
        private final Bundle values = new Bundle();
        private final Map<String, Object> objects = new HashMap<>();

        public Builder() {}

        public Builder(MediaMetadata source) {
            values.putAll(source.values);
            objects.putAll(source.objects);
        }

        public Builder putString(String key, String value) {
            if (value == null) {
                values.remove(key);
                objects.remove(key);
            } else {
                objects.remove(key);
                values.putString(key, value);
            }
            return this;
        }

        public Builder putText(String key, CharSequence value) {
            if (value == null) {
                values.remove(key);
                objects.remove(key);
            } else if (value instanceof String) {
                putString(key, (String) value);
            } else {
                values.remove(key);
                objects.put(key, value);
            }
            return this;
        }

        public Builder putLong(String key, long value) {
            objects.remove(key);
            values.putLong(key, value);
            return this;
        }

        public Builder putBitmap(String key, Bitmap value) {
            values.remove(key);
            if (value == null) {
                objects.remove(key);
            } else {
                objects.put(key, value);
            }
            return this;
        }

        public Builder putRating(String key, Rating value) {
            values.remove(key);
            if (value == null) {
                objects.remove(key);
            } else {
                objects.put(key, value);
            }
            return this;
        }

        public MediaMetadata build() {
            return new MediaMetadata(values, objects);
        }
    }
}
