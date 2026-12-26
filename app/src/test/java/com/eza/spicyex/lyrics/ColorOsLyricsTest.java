package com.eza.spicyex.lyrics;

import com.eza.spicyex.SpotifyTrack;
import com.eza.spicyex.lyrics.providers.LyricsParser;
import com.eza.spicyex.lyrics.providers.NativeLyricsSource;
import com.eza.spicyex.lyrics.session.CanonicalSourceCodec;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ColorOsLyricsTest {
    private final SpotifyTrack track = new SpotifyTrack("Sample \"A\"", "Artist", "Album Name",
            "spotify:track:abc", 0, "", 0, "", 60000, false);
    private final LyricsDocument document = new LyricsDocument();

    private LyricsLine add(long ms, String text) {
        LyricsLine line = new LyricsLine();
        line.startMs = ms;
        line.text = text;
        document.lines.add(line);
        return line;
    }

    private String encode(int offsetMs) {
        return ColorOsLyrics.encode(track, document, offsetMs, ChineseCharacterForm.ORIGINAL, 0L, null);
    }

    private static SyllableSegment addWord(LyricsLine line, long start, long end, int from, int to) {
        return addWord(line.syllables, start, end, from, to);
    }

    private static SyllableSegment addWord(List<SyllableSegment> target, long start, long end, int from, int to) {
        SyllableSegment word = new SyllableSegment();
        word.providerStart = true;
        word.providerEnd = end > start;
        word.startMs = start;
        word.endMs = end;
        word.canonicalStartCp = from;
        word.canonicalEndCp = to;
        target.add(word);
        return word;
    }

    @Test public void metadataContainsBridgeV521ContractFieldsAndLiteralText() {
        document.type = "Syllable";
        document.trackId = "abc";
        add(1257, "[00:02.03] \"Тест\"\n🎧").romanizedText = "test";
        add(1900, "• • •").interlude = true;
        add(2100, "  ");
        add(3100, "♪");
        String json = ColorOsLyrics.encode(track, document, 0, ChineseCharacterForm.ORIGINAL, 7L, null);
        JsonObject info = JsonParser.parseString(json).getAsJsonObject();
        assertEquals(track.uri, info.get("songId").getAsString());
        assertEquals(track.title, info.get("songName").getAsString());
        assertEquals(track.artist, info.get("artist").getAsString());
        assertEquals(track.album, info.get("album").getAsString());
        assertEquals(0, info.get("lyricType").getAsInt());
        assertFalse(info.get("noLyric").getAsBoolean());
        assertEquals("com.spotify.music", info.get("provider").getAsString());
        assertEquals("spicyex-coloros", info.get("source").getAsString());
        assertEquals("abc|Sample \"A\"|Artist|60", info.get("trackKey").getAsString());
        assertEquals(7L, info.get("sessionGeneration").getAsLong());
        String[] rows = info.get("lyric").getAsString().split("\n");
        assertEquals(1, rows.length);
        assertEquals("[00:01.257]\u2060[\u206000:02.03] \"Тест\" 🎧", rows[0]);
        assertFalse(info.has("rawLyric"));
        assertFalse(info.has("translationLyric"));
        assertFalse(info.has("ttml"));
    }

    @Test public void blankAlbumAndNonPositiveGenerationAreOmitted() {
        SpotifyTrack noAlbum = new SpotifyTrack("Title", "Artist|2", "  ", "spotify:track:xyz",
                0, "", 0, "", 123999, false);
        document.type = "Line";
        add(1000, "Line");
        JsonObject info = JsonParser.parseString(
                ColorOsLyrics.encode(noAlbum, document, 0, ChineseCharacterForm.ORIGINAL, 0L, null))
                .getAsJsonObject();
        assertFalse(info.has("album"));
        assertFalse(info.has("sessionGeneration"));
        assertEquals("xyz|Title|Artist 2|123", info.get("trackKey").getAsString());
    }

    @Test public void leadingNonNumericBracketUsesInvisiblePrefixInsteadOfSpace() {
        document.type = "Line";
        add(1000, "[Verse] Hello");
        String row = JsonParser.parseString(encode(0)).getAsJsonObject().get("lyric").getAsString();
        assertEquals("[00:01.000]\u2060[Verse] Hello", row);
    }

    @Test public void aPositiveOffsetAdvancesTheLineButNeverBeforeZero() {
        document.type = "Line";
        add(103, "First");
        add(5123, "Second");
        String[] rows = JsonParser.parseString(encode(500)).getAsJsonObject()
                .get("lyric").getAsString().split("\n");
        assertEquals("[00:00.000]First", rows[0]);
        assertEquals("[00:04.623]Second", rows[1]);
    }

    @Test public void lineTimestampsAreGuaranteedNonDecreasing() {
        document.type = "Line";
        add(3000, "First");
        add(2500, "Second");
        add(4000, "Third");
        String[] rows = JsonParser.parseString(encode(0)).getAsJsonObject()
                .get("lyric").getAsString().split("\n");
        assertEquals("[00:03.000]First", rows[0]);
        assertEquals("[00:03.000]Second", rows[1]);
        assertEquals("[00:04.000]Third", rows[2]);
    }

    @Test public void positiveOffsetKeepsRawWordOrderingAndDoesNotDropWords() {
        document.type = "Word";
        LyricsLine line = add(200, "Test row");
        addWord(line, 200, 400, 0, 4);
        addWord(line, 400, 900, 5, 8);
        JsonObject info = JsonParser.parseString(encode(500)).getAsJsonObject();
        assertEquals("[00:00.000]Test row", info.get("lyric").getAsString());
        assertEquals("[00:00.000]<00:00.000>Test <00:00.000>row<00:00.400>",
                info.get("rawLyric").getAsString());
    }

    @Test public void equalWordStartTimestampsArePreserved() {
        document.type = "Word";
        LyricsLine line = add(1000, "Test row");
        addWord(line, 1000, 1200, 0, 4);
        addWord(line, 1000, 1600, 5, 8);
        JsonObject info = JsonParser.parseString(encode(0)).getAsJsonObject();
        assertEquals("[00:01.000]<00:01.000>Test <00:01.000>row<00:01.600>",
                info.get("rawLyric").getAsString());
    }

    @Test public void realTranslationLaneUsesShiftedTimesAndIgnoresRomanization() {
        document.type = "Line";
        LyricsLine first = add(2000, "Hello");
        first.translatedText = "Привет";
        first.romanizedText = "privet";
        LyricsLine second = add(4000, "World");
        second.providerTranslatedText = "Мир";
        second.translatedText = "Fallback";
        LyricsLine third = add(6000, "Echo");
        third.translatedText = "Echo"; // duplicate of primary lyric is omitted
        LyricsLine fourth = add(8000, "東京");
        fourth.romanizedText = "Tokyo"; // romanization only is omitted

        JsonObject info = JsonParser.parseString(encode(500)).getAsJsonObject();
        assertEquals("[00:01.500]Привет\n[00:03.500]Мир", info.get("translationLyric").getAsString());
    }

    @Test public void ttmlEmitsNamespacesAgentsBackgroundVocalsAndOnlyProviderTimedSpans() {
        document.type = "Syllable";
        document.language = "en";
        LyricsLine lead = add(1000, "Hi you");
        lead.endMs = 3000;
        addWord(lead, 1000, 1500, 0, 2);
        addWord(lead, 1600, 2200, 3, 6);

        LyricsLine duet = add(3200, "Hey back");
        duet.endMs = 5200;
        duet.oppositeAligned = true;
        addWord(duet, 3200, 3600, 0, 3);
        // Second word lacks providerEnd -> TTML must not invent <span> timings for that line.
        SyllableSegment unended = addWord(duet, 3700, 4200, 4, 8);
        unended.providerEnd = false;
        BackgroundLine bg = new BackgroundLine();
        bg.text = "(ooh yeah)";
        bg.startMs = 4300;
        bg.endMs = 5100;
        addWord(bg.syllables, 4300, 4600, 0, 4);
        addWord(bg.syllables, 4700, 5100, 5, 10);
        duet.backgroundLines.add(bg);

        String ttml = JsonParser.parseString(encode(0)).getAsJsonObject().get("ttml").getAsString();
        assertFalse(ttml.contains("\n"));
        assertTrue(ttml.startsWith("<tt xmlns=\"http://www.w3.org/ns/ttml\""));
        assertTrue(ttml.contains("xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\""));
        assertTrue(ttml.contains("xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\""));
        assertTrue(ttml.contains("itunes:timing=\"Word\""));
        assertTrue(ttml.contains("xml:lang=\"en\""));
        assertFalse(ttml.contains("lyricOffset"));
        assertTrue(ttml.contains("<ttm:agent type=\"person\" xml:id=\"v1\"/>"));
        assertTrue(ttml.contains("<ttm:agent type=\"person\" xml:id=\"v2\"/>"));
        assertTrue(ttml.contains("<p begin=\"00:01.000\" end=\"00:03.000\" ttm:agent=\"v1\">"
                + "<span begin=\"00:01.000\" end=\"00:01.500\">Hi</span> "
                + "<span begin=\"00:01.600\" end=\"00:02.200\">you</span></p>"));
        assertTrue(ttml.contains("<p begin=\"00:03.200\" end=\"00:05.200\" ttm:agent=\"v2\">"
                + "<span begin=\"00:03.200\" end=\"00:05.200\">Hey back</span>"
                + "<span ttm:role=\"x-bg\" begin=\"00:04.300\" end=\"00:05.100\">"
                + "<span begin=\"00:04.300\" end=\"00:04.600\">(ooh</span> "
                + "<span begin=\"00:04.700\" end=\"00:05.100\">yeah)</span></span></p>"));
    }

    @Test public void ttmlWrapsBareTextBackgroundAndUsesLineTimingWhenNoMultiSpansExist() {
        document.type = "Line";
        LyricsLine line = add(1000, "A & <B>");
        line.endMs = 3000;
        BackgroundLine bg = new BackgroundLine();
        bg.text = "\"ooh\"\u0007 'yeah'";
        bg.startMs = 500; // earlier than line start -> must clamp to line beginMs
        bg.endMs = 2500;
        line.backgroundLines.add(bg);
        String ttml = JsonParser.parseString(encode(0)).getAsJsonObject().get("ttml").getAsString();
        assertTrue(ttml.contains("itunes:timing=\"Line\""));
        assertFalse(ttml.contains("xml:id=\"v2\""));
        assertFalse(ttml.contains("\u0007"));
        assertTrue(ttml.contains("<p begin=\"00:01.000\" end=\"00:03.000\" ttm:agent=\"v1\">"
                + "<span begin=\"00:01.000\" end=\"00:03.000\">A &amp; &lt;B&gt;</span>"
                + "<span ttm:role=\"x-bg\" begin=\"00:01.000\" end=\"00:02.500\">"
                + "<span begin=\"00:01.000\" end=\"00:02.500\">&quot;ooh&quot; &apos;yeah&apos;</span></span></p>"));
    }

    @Test public void ttmlIsOmittedWhenOnlyOppositeAlignedLinesExist() {
        document.type = "Line";
        add(1000, "Only v2").oppositeAligned = true;
        JsonObject info = JsonParser.parseString(encode(0)).getAsJsonObject();
        assertFalse(info.has("ttml"));
    }

    @Test public void ttmlOver200KCharsIsDroppedWhileKeepingLyric() {
        document.type = "Line";
        LyricsLine lead = add(1000, "Lead");
        lead.oppositeAligned = false;
        LyricsLine duet = add(2000, "Duet");
        duet.oppositeAligned = true;
        for (int i = 0; i < 3500; i++) {
            LyricsLine extra = add(3000 + i * 10L, "L".repeat(30));
            extra.oppositeAligned = (i % 2 == 0);
        }
        JsonObject info = JsonParser.parseString(encode(0)).getAsJsonObject();
        assertFalse(info.has("ttml"));
        assertTrue(info.has("lyric"));
    }

    @Test public void positiveOffsetOmitsClampedTrailingEndTag() {
        document.type = "Word";
        LyricsLine line = add(100, "Hi you");
        addWord(line, 100, 250, 0, 2);
        addWord(line, 250, 400, 3, 6);
        JsonObject info = JsonParser.parseString(encode(500)).getAsJsonObject();
        assertEquals("[00:00.000]<00:00.000>Hi <00:00.000>you", info.get("rawLyric").getAsString());
    }

    @Test public void characterFormAffectsOnlyPublishedLyricAndTtmlBackground() {
        document.type = "Line";
        document.language = "zh";
        LyricsLine source = add(700, "測試");
        BackgroundLine bg = new BackgroundLine();
        bg.text = "歌詞";
        bg.startMs = 1500;
        bg.endMs = 2000;
        source.backgroundLines.add(bg);
        String json = ColorOsLyrics.encode(track, document, 0, ChineseCharacterForm.SIMPLIFIED, 0L, null);
        JsonObject info = JsonParser.parseString(json).getAsJsonObject();
        assertEquals("[00:00.700]测试", info.get("lyric").getAsString());
        assertTrue(info.get("ttml").getAsString().contains("歌词"));
        assertEquals("測試", source.text);
        assertEquals("歌詞", bg.text);
    }

    @Test public void isOwnPayloadRecognizesSpicyExPayloadsOnly() {
        String clear = ColorOsLyrics.encodeClear(track, "", "", "", 1L);
        assertTrue(ColorOsLyrics.isOwnPayload(clear));
        assertFalse(ColorOsLyrics.isOwnPayload("{\"source\":\"other\",\"provider\":\"com.spotify.music\"}"));
        assertFalse(ColorOsLyrics.isOwnPayload("native"));
        String nested = "[".repeat(4000) + "\"spicyex-coloros\"" + "]".repeat(4000);
        assertFalse(ColorOsLyrics.isOwnPayload(nested));
    }

    @Test public void overflowDropsTtmlThenTranslationThenRawKeepingPlainLyric() {
        document.type = "Syllable";
        LyricsLine primary = add(500, "Lead line");
        primary.endMs = 950;
        LyricsLine line = add(1000, "Hello world");
        line.endMs = 2000;
        line.oppositeAligned = true;
        line.translatedText = "Привет мир";
        addWord(line, 1000, 1400, 0, 5);
        addWord(line, 1500, 2000, 6, 11);

        String full = ColorOsLyrics.encode(track, document, 0, ChineseCharacterForm.ORIGINAL, 1L, null);
        JsonObject fullObj = JsonParser.parseString(full).getAsJsonObject();
        assertTrue(fullObj.has("ttml") && fullObj.has("translationLyric") && fullObj.has("rawLyric"));

        String noTtml = ColorOsLyrics.encode(track, document, 0, ChineseCharacterForm.ORIGINAL, 1L,
                json -> !json.contains("\"ttml\""));
        JsonObject noTtmlObj = JsonParser.parseString(noTtml).getAsJsonObject();
        assertFalse(noTtmlObj.has("ttml"));
        assertTrue(noTtmlObj.has("translationLyric"));
        assertTrue(noTtmlObj.has("rawLyric"));

        String noTranslation = ColorOsLyrics.encode(track, document, 0, ChineseCharacterForm.ORIGINAL, 1L,
                json -> !json.contains("\"ttml\"") && !json.contains("\"translationLyric\""));
        JsonObject noTranslationObj = JsonParser.parseString(noTranslation).getAsJsonObject();
        assertFalse(noTranslationObj.has("ttml"));
        assertFalse(noTranslationObj.has("translationLyric"));
        assertTrue(noTranslationObj.has("rawLyric"));

        String plainOnly = ColorOsLyrics.encode(track, document, 0, ChineseCharacterForm.ORIGINAL, 1L,
                json -> !json.contains("\"ttml\"") && !json.contains("\"translationLyric\"")
                        && !json.contains("\"rawLyric\""));
        JsonObject plainObj = JsonParser.parseString(plainOnly).getAsJsonObject();
        assertFalse(plainObj.has("rawLyric"));
        assertEquals("[00:00.500]Lead line\n[00:01.000]Hello world", plainObj.get("lyric").getAsString());

        assertNull(ColorOsLyrics.encode(track, document, 0, ChineseCharacterForm.ORIGINAL, 1L,
                json -> false));
    }

    @Test public void clearPayloadRetainsTrackIdentityAndWithdrawnReason() {
        String clear = ColorOsLyrics.encodeClear(track, "Fallback", "FallbackArtist", "spotify:track:fb", 9L);
        assertTrue(ColorOsLyrics.isWithdrawnPayload(clear));
        JsonObject obj = JsonParser.parseString(clear).getAsJsonObject();
        assertEquals(track.uri, obj.get("songId").getAsString());
        assertEquals(track.title, obj.get("songName").getAsString());
        assertEquals(track.artist, obj.get("artist").getAsString());
        assertEquals(0, obj.get("lyricType").getAsInt());
        assertEquals(" ", obj.get("lyric").getAsString());
        assertTrue(obj.get("noLyric").getAsBoolean());
        assertEquals("withdrawn", obj.get("noLyricReason").getAsString());
        assertEquals(9L, obj.get("sessionGeneration").getAsLong());
        assertFalse(ColorOsLyrics.isWithdrawnPayload("{\"noLyric\":true}"));
    }

    @Test public void aStaticDocumentNeverGetsFakeTimings() {
        document.type = "Static";
        add(0, "Untimed");
        assertNull(encode(0));
    }

    @Test public void aMismatchedSourceIsNeverAttachedToTheCurrentSong() {
        document.type = "Line";
        document.trackId = "other";
        add(500, "Different track");
        assertNull(encode(0));
    }

    @Test public void onlyAuthoredCuesSurviveCaptureCopyCacheAndOffset() {
        NativeLyricsSource nativeSource = new NativeLyricsSource(null, null);
        AtomicReference<LyricsDocument> result = new AtomicReference<>();
        nativeSource.addNativeListener((id, doc) -> result.set(doc));
        nativeSource.captureColorLyricsResponse("abc", "{\"lines\":[{\"words\":\"Test row!\","
                + "\"startTimeMs\":1253,\"syllables\":[{\"startTimeMs\":1253,\"numChars\":5},"
                + "{\"startTimeMs\":1836,\"numChars\":4}]},{\"words\":\"Next\",\"startTimeMs\":3034}]}");
        String cached = CanonicalSourceCodec.encode(LyricsDocument.copyOf(result.get()), 1, "digest", 1);
        LyricsDocument restored = CanonicalSourceCodec.decode(cached).document;
        JsonObject info = JsonParser.parseString(
                ColorOsLyrics.encode(track, restored, 250, ChineseCharacterForm.ORIGINAL, 0L, null))
                .getAsJsonObject();
        assertEquals("[00:01.003]Test row!\n[00:02.784]Next", info.get("lyric").getAsString());
        assertEquals("[00:01.003]<00:01.003>Test <00:01.586>row!\n[00:02.784]Next",
                info.get("rawLyric").getAsString());
    }

    @Test public void timedCharactersUseCodePointsAndKeepTheSourceEnd() {
        document.type = "Syllable";
        LyricsLine line = add(60001, "🎧你好");
        addWord(line, 60001, 60221, 0, 1);
        addWord(line, 60221, 60442, 1, 2);
        addWord(line, 60442, 60887, 2, 3);
        JsonObject info = JsonParser.parseString(encode(0)).getAsJsonObject();
        assertEquals("[01:00.001]<01:00.001>🎧<01:00.221>你<01:00.442>好<01:00.887>",
                info.get("rawLyric").getAsString());
    }

    @Test public void aMissingWordStartForcesLineSyncEvenWhenTheRendererSuppliesOne() {
        document.type = "Word";
        LyricsLine line = add(1000, "Test row");
        addWord(line, 1000, 1250, 0, 4);
        addWord(line, 1250, 1600, 5, 8).providerStart = false;
        assertFalse(JsonParser.parseString(encode(0)).getAsJsonObject().has("rawLyric"));
    }

    @Test public void parserFallbackTimesAreLocalToSpicyEx() {
        LyricsDocument parsed = new LyricsParser(null).parseSpicyLyrics(null, track,
                "{\"Type\":\"Syllable\",\"Content\":[{\"Type\":\"Vocal\",\"Lead\":{"
                        + "\"StartTime\":1,\"EndTime\":3,\"Text\":\"Sample row\","
                        + "\"Syllables\":[{\"Text\":\"Sample\",\"StartTime\":1},{\"Text\":\"row\"}]}}]}", false);
        assertEquals(2000L, parsed.lines.get(0).syllables.get(1).startMs);
        JsonObject info = JsonParser.parseString(ColorOsLyrics.encode(track, parsed, 0,
                ChineseCharacterForm.ORIGINAL, 0L, null)).getAsJsonObject();
        assertEquals("[00:01.000]Sample row", info.get("lyric").getAsString());
        assertFalse(info.has("rawLyric"));
    }

    @Test public void importedTtmlPublishesGenuineSyllablesWithoutAddingSpaces() {
        LyricsDocument parsed = new LyricsParser(null).parseAmllTtml(null, track,
                "<tt><body><p begin=\"1s\" end=\"3s\"><span begin=\"1s\" end=\"1.7s\">Те</span>"
                        + "<span begin=\"1.7s\" end=\"2.2s\">ст</span></p></body></tt>");
        JsonObject info = JsonParser.parseString(ColorOsLyrics.encode(track, parsed, 0,
                ChineseCharacterForm.ORIGINAL, 0L, null)).getAsJsonObject();
        assertEquals("[00:01.000]<00:01.000>Те<00:01.700>ст<00:02.200>", info.get("rawLyric").getAsString());
    }

    @Test public void outOfOrderTimingsAreNotRedistributed() {
        document.type = "Word";
        LyricsLine line = add(1000, "Test row");
        addWord(line, 1600, 1900, 0, 4);
        addWord(line, 1150, 1400, 5, 8);
        assertFalse(JsonParser.parseString(encode(0)).getAsJsonObject().has("rawLyric"));
    }
}
