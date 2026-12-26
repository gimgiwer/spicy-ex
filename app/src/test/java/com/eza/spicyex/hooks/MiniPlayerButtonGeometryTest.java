package com.eza.spicyex.hooks;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class MiniPlayerButtonGeometryTest {
    @Test
    public void adHeightKeepsButtonOnBottomControlRow() {
        assertEquals(950f, LyricsActivityTakeoverHook.controlRowCenterY(900f, 100, 100), 0.01f);
        assertEquals(950f, LyricsActivityTakeoverHook.controlRowCenterY(700f, 300, 100), 0.01f);
    }

    @Test
    public void footerButtonUsesSpaceAfterShareControl() {
        assertEquals(852f, LyricsActivityTakeoverHook.extraLyricsButtonLeft(
                0f, 1080f, 120f, 780f, 840f, 12f), 0.01f);
    }

    @Test
    public void footerButtonMovesBeforeShareWhenRightEdgeIsOccupied() {
        assertEquals(848f, LyricsActivityTakeoverHook.extraLyricsButtonLeft(
                0f, 1080f, 120f, 980f, 1040f, 12f), 0.01f);
    }

    @Test
    public void footerButtonFallsBackToHostEndWithoutShareControl() {
        assertEquals(948f, LyricsActivityTakeoverHook.extraLyricsButtonLeft(
                0f, 1080f, 120f, Float.NaN, Float.NaN, 12f), 0.01f);
    }

    @Test
    public void footerButtonStaysInsideTooNarrowHost() {
        assertEquals(0f, LyricsActivityTakeoverHook.extraLyricsButtonLeft(
                0f, 80f, 120f, Float.NaN, Float.NaN, 12f), 0.01f);
    }
}
