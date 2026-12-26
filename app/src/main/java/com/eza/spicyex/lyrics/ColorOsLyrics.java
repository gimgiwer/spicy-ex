package com.eza.spicyex.lyrics;

import android.os.Build;

import com.eza.spicyex.SpotifyTrack;
import com.eza.spicyex.lyrics.language.ChineseCharacterConverter;
import com.eza.spicyex.lyrics.language.ReadingLanguagePolicy;
import com.eza.spicyex.lyrics.session.LyricsSourcePolicy;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Formats a synced timeline for ColorOS / ColorOS-Live-Lyrics-Bridge v5.2.1 {@code lyricInfo}.
 * Stock ColorOS reads {@code lyric}; Bridge also reads {@code rawLyric}, {@code translationLyric}
 * and {@code ttml}.
 */
public final class ColorOsLyrics {
    public static final String PROVIDER = "com.spotify.music";
    public static final String SOURCE = "spicyex-coloros";
    public static final String WITHDRAWN_REASON = "withdrawn";
    // Stock OplusMediaDataManagerExImpl ignores "" when song info is unchanged; " " clears lines.
    public static final String CLEAR_LYRIC = " ";
    // Leave headroom inside the 1 MiB Binder transaction buffer for artwork and other metadata.
    public static final int MAX_METADATA_PARCEL_BYTES = 512 * 1024;
    // Reference Bridge Providers cap TTML at 120K-200K chars; Bridge drops TTML above 512K chars.
    static final int MAX_TTML_CHARS = 200 * 1024;

    private static final String[] DROP_ORDER = {"ttml", "translationLyric", "rawLyric"};
    private static final String INVISIBLE_PREFIX = "\u2060";
    private static final Pattern LITERAL_TAG = Pattern.compile("([\\[<])(?=[0-9]{1,3}:[0-9])");
    private static final String TTML_NS = "<tt xmlns=\"http://www.w3.org/ns/ttml\""
            + " xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\""
            + " xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\"";

    private ColorOsLyrics() {}

    public static boolean supportedDevice() {
        return Build.VERSION.SDK_INT >= 37 && ("OPPO".equalsIgnoreCase(Build.MANUFACTURER)
                || "realme".equalsIgnoreCase(Build.MANUFACTURER)
                || "OnePlus".equalsIgnoreCase(Build.MANUFACTURER));
    }

    public static String encode(SpotifyTrack track, LyricsDocument document, int offsetMs,
                                ChineseCharacterForm form, long sessionGeneration,
                                Predicate<String> fits) {
        if (track == null || document == null || !LyricsSourcePolicy.isSynced(document.type)) return null;
        if (!LyricUtils.isBlank(document.trackId)
                && !CatalogSource.bareTrackId(document.trackId).equals(LyricUtils.trackIdFromUri(track.uri))) {
            return null;
        }

        String docLang = document.detectedChinese ? "zh" : document.language;
        StringBuilder rows = new StringBuilder();
        StringBuilder enhanced = "Line".equalsIgnoreCase(document.type) ? null : new StringBuilder();
        StringBuilder translations = new StringBuilder();
        List<TtmlLine> ttmlLines = new ArrayList<>();
        boolean hasWords = false;
        boolean hasTranslations = false;
        boolean hasPrimary = false;
        boolean hasSecondary = false;
        boolean hasBackground = false;
        boolean hasTtmlWordSpans = false;
        long previousLineShiftedMs = 0L;

        for (LyricsLine line : document.lines) {
            if (line == null || line.interlude || line.startMs < 0 || LyricUtils.isBlank(line.text)) continue;
            ChineseCharacterConverter.Projection display = projectText(line.text, line.detection, docLang, form);
            String text = clean(display.text).trim();
            if (text.isEmpty() || "♪".equals(text)) continue;

            long shiftedLineMs = Math.max(previousLineShiftedMs, shiftedTimeMs(line.startMs, offsetMs));
            previousLineShiftedMs = shiftedLineMs;
            String tag = "[" + formatTimeMs(shiftedLineMs) + "]";
            // Adjacent square brackets are extra timestamps in the stock parser; \u2060 is invisible.
            String plain = prefixIfBracket(text);
            if (rows.length() > 0) rows.append('\n');
            rows.append(tag).append(plain);

            TimedWordsResult words = null;
            if (enhanced != null) {
                StringBuilder lineEnhanced = new StringBuilder();
                words = parseWordSpans(line.syllables, display, line.startMs, offsetMs, shiftedLineMs,
                        false, lineEnhanced);
                if (enhanced.length() > 0) enhanced.append('\n');
                enhanced.append(tag).append(words == null ? plain : lineEnhanced);
                hasWords |= words != null;
            }

            String translation = realTranslation(line, text);
            if (translation != null) {
                if (translations.length() > 0) translations.append('\n');
                translations.append(tag).append(prefixIfBracket(translation));
                hasTranslations = true;
            }

            List<TtmlBackground> bgs = collectBackgrounds(line, shiftedLineMs, offsetMs, docLang, form);
            if (line.oppositeAligned) hasSecondary = true; else hasPrimary = true;
            hasBackground |= !bgs.isEmpty();

            long leadEndShiftedMs = Math.max(shiftedLineMs, shiftedTimeMs(Math.max(line.startMs, line.endMs), offsetMs));
            if (words != null && words.endShiftedMs > leadEndShiftedMs) leadEndShiftedMs = words.endShiftedMs;
            long lineEndShiftedMs = leadEndShiftedMs;
            List<TtmlSpan> ttmlSpans = words != null && words.allProviderEnd ? words.spans : null;
            hasTtmlWordSpans |= ttmlSpans != null;
            for (TtmlBackground bg : bgs) {
                if (bg.endMs > lineEndShiftedMs) lineEndShiftedMs = bg.endMs;
                hasTtmlWordSpans |= bg.spans != null;
            }
            ttmlLines.add(new TtmlLine(shiftedLineMs, leadEndShiftedMs, lineEndShiftedMs, text,
                    line.oppositeAligned, ttmlSpans, bgs));
        }

        if (rows.length() == 0) return null;

        boolean hasDuet = hasPrimary && hasSecondary;
        JsonObject info = new JsonObject();
        info.addProperty("songName", LyricUtils.safe(track.title));
        info.addProperty("artist", LyricUtils.safe(track.artist));
        if (!LyricUtils.isBlank(track.album)) info.addProperty("album", track.album.trim());
        info.addProperty("songId", LyricUtils.safe(track.uri));
        info.addProperty("lyricType", 0);
        info.addProperty("noLyric", false);
        info.addProperty("provider", PROVIDER);
        info.addProperty("source", SOURCE);
        info.addProperty("trackKey", buildTrackKey(track));
        if (sessionGeneration > 0) info.addProperty("sessionGeneration", sessionGeneration);
        info.addProperty("lyric", rows.toString());

        if (hasWords && enhanced != null) info.addProperty("rawLyric", enhanced.toString());
        if (hasTranslations) info.addProperty("translationLyric", translations.toString());
        if (hasDuet || hasBackground) {
            String ttml = buildTtml(ttmlLines, document.language, hasDuet, hasTtmlWordSpans);
            if (ttml != null) info.addProperty("ttml", ttml);
        }

        // Overflow drop order: ttml -> translationLyric -> rawLyric -> keep plain lyric.
        String candidate = info.toString();
        if (fits == null || fits.test(candidate)) return candidate;
        for (String lane : DROP_ORDER) {
            if (!info.has(lane)) continue;
            info.remove(lane);
            candidate = info.toString();
            if (fits.test(candidate)) return candidate;
        }
        return null;
    }

    public static String encodeClear(SpotifyTrack track, String fallbackTitle, String fallbackArtist,
                                     String fallbackMediaId, long sessionGeneration) {
        String songId = track != null && !LyricUtils.isBlank(track.uri)
                ? track.uri : LyricUtils.safe(fallbackMediaId);
        String songName = track != null && !LyricUtils.isBlank(track.title)
                ? track.title : LyricUtils.safe(fallbackTitle);
        String artist = track != null && !LyricUtils.isBlank(track.artist)
                ? track.artist : LyricUtils.safe(fallbackArtist);
        if (songId.isEmpty()) songId = "spicyex:clear";

        JsonObject info = new JsonObject();
        info.addProperty("songId", songId);
        info.addProperty("songName", songName);
        info.addProperty("artist", artist);
        info.addProperty("lyricType", 0);
        info.addProperty("lyric", CLEAR_LYRIC);
        info.addProperty("provider", PROVIDER);
        info.addProperty("source", SOURCE);
        if (track != null) info.addProperty("trackKey", buildTrackKey(track));
        if (sessionGeneration > 0) info.addProperty("sessionGeneration", sessionGeneration);
        info.addProperty("noLyric", true);
        info.addProperty("noLyricReason", WITHDRAWN_REASON);
        return info.toString();
    }

    public static boolean isWithdrawnPayload(String json) {
        JsonObject obj = parseObject(json, "\"noLyric\"", "\"noLyricReason\"");
        if (obj == null) return false;
        return obj.has("noLyric") && obj.get("noLyric").isJsonPrimitive() && obj.get("noLyric").getAsBoolean()
                && obj.has("noLyricReason") && obj.get("noLyricReason").isJsonPrimitive()
                && !obj.get("noLyricReason").getAsString().trim().isEmpty();
    }

    public static boolean isOwnPayload(String json) {
        JsonObject obj = parseObject(json, SOURCE);
        if (obj == null) return false;
        return obj.has("source") && obj.get("source").isJsonPrimitive()
                && SOURCE.equals(obj.get("source").getAsString())
                && obj.has("provider") && obj.get("provider").isJsonPrimitive()
                && PROVIDER.equals(obj.get("provider").getAsString());
    }

    public static String buildTrackKey(SpotifyTrack track) {
        if (track == null) return "|||0";
        String id = LyricUtils.trackIdFromUri(track.uri);
        if (LyricUtils.isBlank(id)) id = LyricUtils.safe(track.uri);
        return keyPart(id) + "|" + keyPart(track.title) + "|" + keyPart(track.artist)
                + "|" + Math.max(0L, track.duration / 1000L);
    }

    public static String describeLanes(String json) {
        if (json == null) return "none";
        StringBuilder out = new StringBuilder("lyric");
        if (json.contains("\"rawLyric\":")) out.append(",raw");
        if (json.contains("\"translationLyric\":")) out.append(",tr");
        if (json.contains("\"ttml\":")) out.append(",ttml");
        return out.toString();
    }

    private static JsonObject parseObject(String json, String... hints) {
        if (json == null || json.length() > MAX_METADATA_PARCEL_BYTES) return null;
        for (String hint : hints) {
            if (!json.contains(hint)) return null;
        }
        try {
            return JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException | StackOverflowError ignored) {
            return null;
        }
    }

    private static ChineseCharacterConverter.Projection projectText(
            String text, DetectionResult detection, String docLang, ChineseCharacterForm form) {
        boolean chinese = form != ChineseCharacterForm.ORIGINAL
                && "zh".equals(ReadingLanguagePolicy.language(text, detection, docLang));
        return ChineseCharacterConverter.project(text, chinese ? form : ChineseCharacterForm.ORIGINAL);
    }

    private static String keyPart(String value) {
        return value == null ? "" : value.replace('|', ' ').replace('\r', ' ').replace('\n', ' ').trim();
    }

    private static String prefixIfBracket(String text) {
        return text.startsWith("[") ? INVISIBLE_PREFIX + text : text;
    }

    private static String realTranslation(LyricsLine line, String primaryText) {
        String candidate = !LyricUtils.isBlank(line.providerTranslatedText)
                ? line.providerTranslatedText : line.translatedText;
        if (LyricUtils.isBlank(candidate)) return null;
        String cleaned = clean(candidate).trim();
        return (cleaned.isEmpty() || cleaned.equals(primaryText)) ? null : cleaned;
    }

    private static TimedWordsResult parseWordSpans(List<SyllableSegment> syllables,
                                                   ChineseCharacterConverter.Projection display,
                                                   long lineStartMs, int offsetMs, long shiftedLineMs,
                                                   boolean requireProviderEnd, StringBuilder enhancedOut) {
        if (syllables == null || syllables.size() < 2) return null;
        List<TtmlSpan> spans = new ArrayList<>(syllables.size());
        long previousRaw = -1;
        long previousShifted = shiftedLineMs;
        int cursor = 0;
        boolean allProviderEnd = true;
        for (SyllableSegment word : syllables) {
            if (word == null || !word.providerStart || word.startMs < lineStartMs
                    || word.startMs < previousRaw || word.canonicalStartCp < cursor
                    || word.canonicalEndCp <= word.canonicalStartCp
                    || word.canonicalEndCp > display.sourceCodePointCount()) return null;
            if (requireProviderEnd && (!word.providerEnd || word.endMs <= word.startMs)) return null;
            String sep = display.slice(cursor, word.canonicalStartCp);
            if (!sep.trim().isEmpty()) return null;
            String piece = display.slice(word.canonicalStartCp, word.canonicalEndCp);
            if (piece.trim().isEmpty()) return null;
            long shiftedStart = Math.max(previousShifted, shiftedTimeMs(word.startMs, offsetMs));
            String cleanSep = clean(sep);
            String cleanPiece = clean(piece);
            if (enhancedOut != null) {
                enhancedOut.append(cleanSep).append('<').append(formatTimeMs(shiftedStart)).append('>').append(cleanPiece);
            }
            long shiftedEnd = shiftedStart;
            if (word.providerEnd && word.endMs > word.startMs) {
                shiftedEnd = Math.max(shiftedStart, shiftedTimeMs(word.endMs, offsetMs));
            } else {
                allProviderEnd = false;
            }
            spans.add(new TtmlSpan(cleanSep, cleanPiece, shiftedStart, shiftedEnd));
            // Track raw provider start so a positive offsetMs never rejects earlier words in the line.
            previousRaw = word.startMs;
            previousShifted = shiftedStart;
            cursor = word.canonicalEndCp;
        }
        if (!display.slice(cursor, display.sourceCodePointCount()).trim().isEmpty()) return null;
        SyllableSegment last = syllables.get(syllables.size() - 1);
        long endShiftedMs = previousShifted;
        if (last.providerEnd && last.endMs > previousRaw) {
            long candidateEnd = shiftedTimeMs(last.endMs, offsetMs);
            if (candidateEnd > previousShifted) {
                if (enhancedOut != null) enhancedOut.append('<').append(formatTimeMs(candidateEnd)).append('>');
                endShiftedMs = candidateEnd;
            }
        }
        return new TimedWordsResult(spans, endShiftedMs, allProviderEnd);
    }

    private static List<TtmlBackground> collectBackgrounds(LyricsLine line, long shiftedLineMs, int offsetMs,
                                                           String docLang, ChineseCharacterForm form) {
        List<TtmlBackground> result = new ArrayList<>();
        if (line.backgroundLines == null || line.backgroundLines.isEmpty()) return result;
        for (BackgroundLine bg : line.backgroundLines) {
            if (bg == null || LyricUtils.isBlank(bg.text) || bg.startMs < 0) continue;
            ChineseCharacterConverter.Projection display = projectText(bg.text, null, docLang, form);
            String bgText = clean(display.text).trim();
            if (bgText.isEmpty()) continue;
            long beginMs = Math.max(shiftedLineMs, shiftedTimeMs(bg.startMs, offsetMs));
            long endMs = bg.endMs > bg.startMs ? Math.max(beginMs, shiftedTimeMs(bg.endMs, offsetMs)) : beginMs;
            TimedWordsResult parsed = parseWordSpans(bg.syllables, display, bg.startMs, offsetMs, beginMs,
                    true, null);
            List<TtmlSpan> spans = parsed == null ? null : parsed.spans;
            if (parsed != null && parsed.endShiftedMs > endMs) endMs = parsed.endShiftedMs;
            result.add(new TtmlBackground(bgText, beginMs, endMs, spans));
        }
        return result;
    }

    private static String buildTtml(List<TtmlLine> lines, String language, boolean hasDuet, boolean hasWordSpans) {
        StringBuilder xml = new StringBuilder();
        xml.append(TTML_NS).append(" itunes:timing=\"").append(hasWordSpans ? "Word" : "Line").append('"');
        if (!LyricUtils.isBlank(language)) {
            xml.append(" xml:lang=\"").append(escapeXml(language.trim())).append('"');
        }
        xml.append("><head><metadata><ttm:agent type=\"person\" xml:id=\"v1\"/>");
        if (hasDuet) xml.append("<ttm:agent type=\"person\" xml:id=\"v2\"/>");
        xml.append("</metadata></head><body><div>");
        for (TtmlLine line : lines) {
            xml.append("<p begin=\"").append(formatTimeMs(line.beginMs))
                    .append("\" end=\"").append(formatTimeMs(line.endMs))
                    .append("\" ttm:agent=\"").append(hasDuet && line.oppositeAligned ? "v2" : "v1").append("\">");
            appendSpansOrLine(xml, line.spans, line.beginMs, line.leadEndMs, line.text);
            for (TtmlBackground bg : line.backgrounds) {
                xml.append("<span ttm:role=\"x-bg\" begin=\"").append(formatTimeMs(bg.beginMs))
                        .append("\" end=\"").append(formatTimeMs(bg.endMs)).append("\">");
                appendSpansOrLine(xml, bg.spans, bg.beginMs, bg.endMs, bg.text);
                xml.append("</span>");
            }
            xml.append("</p>");
            if (xml.length() > MAX_TTML_CHARS) return null;
        }
        xml.append("</div></body></tt>");
        return xml.length() <= MAX_TTML_CHARS ? xml.toString() : null;
    }

    private static void appendSpansOrLine(StringBuilder xml, List<TtmlSpan> spans,
                                          long beginMs, long endMs, String fallbackText) {
        if (spans != null && !spans.isEmpty()) {
            for (TtmlSpan span : spans) {
                if (!span.separator.isEmpty()) xml.append(escapeXml(span.separator));
                xml.append("<span begin=\"").append(formatTimeMs(span.beginMs))
                        .append("\" end=\"").append(formatTimeMs(span.endMs)).append("\">")
                        .append(escapeXml(span.text)).append("</span>");
            }
            return;
        }
        // lyrics-core-jvm 0.4.7 drops ttm:agent alignment and bare-text x-bg without an inner span.
        xml.append("<span begin=\"").append(formatTimeMs(beginMs))
                .append("\" end=\"").append(formatTimeMs(endMs)).append("\">")
                .append(escapeXml(fallbackText)).append("</span>");
    }

    private static String escapeXml(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 && ch != '\t' && ch != '\n' && ch != '\r') continue;
            if (ch == '\uFFFE' || ch == '\uFFFF' || Character.isSurrogate(ch)) {
                if (Character.isHighSurrogate(ch) && i + 1 < value.length()
                        && Character.isLowSurrogate(value.charAt(i + 1))) {
                    out.append(ch).append(value.charAt(++i));
                }
                continue;
            }
            switch (ch) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                case '"': out.append("&quot;"); break;
                case '\'': out.append("&apos;"); break;
                default: out.append(ch); break;
            }
        }
        return out.toString();
    }

    private static String clean(String text) {
        // A word joiner keeps a literal time-like string visible without introducing another cue.
        return LITERAL_TAG.matcher(text.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' '))
                .replaceAll("$1" + INVISIBLE_PREFIX);
    }

    private static long shiftedTimeMs(long ms, int offsetMs) {
        return Math.max(0L, ms - offsetMs);
    }

    private static String formatTimeMs(long t) {
        long safe = Math.max(0L, t);
        return String.format(Locale.ROOT, "%02d:%02d.%03d", safe / 60000, safe / 1000 % 60, safe % 1000);
    }

    private static final class TimedWordsResult {
        final List<TtmlSpan> spans;
        final long endShiftedMs;
        final boolean allProviderEnd;

        TimedWordsResult(List<TtmlSpan> spans, long endShiftedMs, boolean allProviderEnd) {
            this.spans = spans;
            this.endShiftedMs = endShiftedMs;
            this.allProviderEnd = allProviderEnd;
        }
    }

    private static final class TtmlSpan {
        final String separator;
        final String text;
        final long beginMs;
        final long endMs;

        TtmlSpan(String separator, String text, long beginMs, long endMs) {
            this.separator = separator;
            this.text = text;
            this.beginMs = beginMs;
            this.endMs = endMs;
        }
    }

    private static final class TtmlBackground {
        final String text;
        final long beginMs;
        final long endMs;
        final List<TtmlSpan> spans;

        TtmlBackground(String text, long beginMs, long endMs, List<TtmlSpan> spans) {
            this.text = text;
            this.beginMs = beginMs;
            this.endMs = endMs;
            this.spans = spans;
        }
    }

    private static final class TtmlLine {
        final long beginMs;
        final long leadEndMs;
        final long endMs;
        final String text;
        final boolean oppositeAligned;
        final List<TtmlSpan> spans;
        final List<TtmlBackground> backgrounds;

        TtmlLine(long beginMs, long leadEndMs, long endMs, String text, boolean oppositeAligned,
                 List<TtmlSpan> spans, List<TtmlBackground> backgrounds) {
            this.beginMs = beginMs;
            this.leadEndMs = leadEndMs;
            this.endMs = endMs;
            this.text = text;
            this.oppositeAligned = oppositeAligned;
            this.spans = spans;
            this.backgrounds = backgrounds;
        }
    }
}
