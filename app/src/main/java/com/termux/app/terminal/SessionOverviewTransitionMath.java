package com.termux.app.terminal;

/**
 * Pure timing and interpolation math for the overview opening and closing transitions.
 *
 * <p>The controller feeds the animator's 0..1 progress through these functions so the visual
 * rules (the opening strip copy stays opaque until the final frame, and the closing strip copy
 * is opaque from the first frame) are testable without a running view hierarchy.</p>
 */
public final class SessionOverviewTransitionMath {

    private SessionOverviewTransitionMath() {}

    /** Total flight time. Short enough to feel immediate, long enough to read as motion. */
    public static final long DURATION_MS = 300L;

    /**
     * The reveal is the exact time reverse of the X-button close: same duration and scale
     * endpoint, played from transparent/small to opaque/full size.
     */
    public static final long ADD_APPEAR_DURATION_MS = 160L;
    public static final float ADD_APPEAR_START_SCALE = 0.92f;

    /**
     * Progress by which the copy of a flying tab at its source has fully faded out. The fade
     * covers the first third of the flight, so the tab disappears after travelling 33% of its
     * path and crosses the remaining sixth of the line — one third of the source half —
     * invisibly.
     */
    public static final float TAB_FADE_OUT_END = 1f / 3f;

    /**
     * Progress at which the copy of a flying tab at its target starts fading in. The fade covers
     * the last third of the flight, so the target half is traversed invisibly until 67% of the
     * path and only then reappears.
     */
    public static final float TAB_FADE_IN_START = 2f / 3f;

    /** Fraction of the path at which the source copy hands over to the target copy. */
    public static final float TAB_MOTION_SPLIT = 0.5f;

    /**
     * Whether a flying tab carries its card thumbnail along the same path.
     *
     * <p>Every tab flies, including tabs whose cards are scrolled outside the overview viewport.
     * An off-screen card stays in its slot and only the tab ghost travels to or from that slot;
     * moving the card itself could drag an unseen thumbnail into view. A card that owns the
     * terminal frame is never carried by its tab, because that frame already animates the
     * terminal.</p>
     */
    public static boolean tabCarriesCard(boolean cardVisible, boolean ownsTerminalFrame) {
        return cardVisible && !ownsTerminalFrame;
    }

    /** Progress by which a closing ghost that inherited a hover lift is fully opaque. */
    public static final float CLOSING_HOVER_HANDOFF_END = 0.25f;

    /** Progress at which the inherited hover shadow is fully transparent. */
    public static final float CLOSING_SHADOW_FADE_END = 0.5f;

    public static float clamp01(float value) {
        if (Float.isNaN(value)) return 0f;
        if (value <= 0f) return 0f;
        if (value >= 1f) return 1f;
        return value;
    }

    /**
     * A fade that stays at zero until {@code start}, then rises linearly to one at the end of
     * the transition.
     */
    public static float fadeIn(float progress, float start) {
        final float p = clamp01(progress);
        final float from = clamp01(start);
        if (p >= 1f) return 1f;
        if (p <= from) return 0f;
        if (from >= 1f) return 0f;
        return clamp01((p - from) / (1f - from));
    }

    /**
     * Opacity of the copy of a flying tab that is still at its source size and title.
     *
     * <p>The tab leaves immediately: it fades out over the first third of the flight while
     * moving along the first third of the source-to-target line at the size and title it had
     * in the strip or on the card. Only its position is interpolated; no text is re-laid out.</p>
     */
    public static float tabSourceAlpha(float progress) {
        final float p = clamp01(progress);
        if (p >= TAB_FADE_OUT_END) return 0f;
        return 1f - p / TAB_FADE_OUT_END;
    }

    /**
     * Opacity of the copy of a flying tab that is already at its target size and title.
     *
     * <p>The target copy stays invisible until 67% of the path, then fades in over the last
     * third while moving the rest of the way. The source and target fades never overlap, so
     * the tab is never drawn twice.</p>
     */
    public static float tabTargetAlpha(float progress) {
        return fadeIn(progress, TAB_FADE_IN_START);
    }

    /**
     * Scale of the newly added tab when it starts materialising in its reserved strip slot.
     * The reveal is deliberately subtle: the slot is already final, so a large grow would read
     * as a second layout rather than the tab settling into place.
     */
    public static final float NEW_TAB_REVEAL_SCALE = 0.96f;

    /** Scale of the newly added tab's target-phase reveal. */
    public static float newTabRevealScale(float progress) {
        return lerp(NEW_TAB_REVEAL_SCALE, 1f, tabTargetAlpha(progress));
    }

    /**
     * Fraction of the source-to-target centre line covered by the source copy of a flying tab.
     * It advances linearly from 0 to {@link #TAB_MOTION_SPLIT} over the first half of the flight.
     * The fade ends at one third of that line; the remaining sixth of the path — one third of
     * the source half — is traversed invisibly before the hand-off.
     */
    public static float tabSourcePathFraction(float progress) {
        if (TAB_MOTION_SPLIT <= 0f) return TAB_MOTION_SPLIT;
        return Math.min(clamp01(progress), TAB_MOTION_SPLIT);
    }

    /**
     * Fraction of the source-to-target centre line covered by the target copy of a flying tab.
     * It advances linearly from {@link #TAB_MOTION_SPLIT} to 1 over the second half of the
     * flight. The target stays invisible for the first third of that segment and fades in from
     * the 67% point of the line.
     */
    public static float tabTargetPathFraction(float progress) {
        final float p = clamp01(progress);
        if (TAB_MOTION_SPLIT <= 0f) return p;
        if (TAB_MOTION_SPLIT >= 1f) return 1f;
        return Math.max(p, TAB_MOTION_SPLIT);
    }

    /**
     * Final terminal preview opacity. The opening flight keeps the card preview hidden until
     * the frame has landed, so the flying terminal disappears in one step at the very end
     * instead of dissolving into the thumbnail.
     */
    public static float previewAlpha(float progress) {
        return clamp01(progress) >= 1f ? 1f : 0f;
    }

    /** Flying terminal frame opacity, the exact inverse of {@link #previewAlpha(float)}. */
    public static float ghostAlpha(float progress) {
        return 1f - previewAlpha(progress);
    }

    /**
     * Expanding terminal frame opacity for the closing flight.
     *
     * <p>The frame is fully opaque on the first frame: the selected thumbnail starts growing
     * immediately instead of fading in over the card preview. The preview is hidden for the
     * whole flight, so the expansion reads as one continuous resize from the card to the
     * terminal.</p>
     */
    public static float closingGhostAlpha(float progress) {
        return 1f;
    }

    /** Card preview opacity during the closing flight; hidden from the first frame. */
    public static float closingPreviewAlpha(float progress) {
        return 0f;
    }

    /**
     * Opacity of a closing ghost selected from a lifted card. It inherits the card's frozen
     * opacity, then returns to full over the first quarter of the flight. A normal tap passes
     * {@code 1f} and is unaffected.
     */
    public static float closingHoverAlpha(float startAlpha, float progress) {
        final float start = clamp01(startAlpha);
        final float ramp = clamp01(progress / CLOSING_HOVER_HANDOFF_END);
        return start + (1f - start) * ramp;
    }

    /**
     * Colour-alpha fraction of the shadow handed off from a hovered card. The lift opacity that
     * also dims this shadow lives on the ghost view (see {@link #closingHoverAlpha(float, float)})
     * exactly as it did at the last commit; this helper only owns the colour fade to zero at the
     * halfway point.
     */
    public static float closingShadowAlpha(float progress) {
        return 1f - clamp01(progress / CLOSING_SHADOW_FADE_END);
    }

    /**
     * Strip copy opacity while the terminal and its tab fly into the grid.
     *
     * <p>The strip is behind the overview backdrop. A copy of it is drawn above the
     * backdrop and follows this fade, so the panel does not simply vanish on the first frame.</p>
     */
    public static float openingTabPanelAlpha(float progress) {
        return 1f - clamp01(progress);
    }

    /**
     * Strip copy opacity while the selected terminal expands back out.
     *
     * <p>This is the reverse of {@link #openingTabPanelAlpha(float)}: the final strip, already
     * scrolled and with the target tab selected, fades in behind the flying tab.</p>
     */
    public static float closingTabPanelAlpha(float progress) {
        return clamp01(progress);
    }

    /**
     * Opacity of every non-active opening card. All cards use the flying tab's target fade:
     * invisible until 67% of the path, then visible over the last third. A card outside the
     * viewport stays in its slot while only its tab flies to that slot, but its appearance must
     * still coincide with the cards that travel together with their tabs. The active card is
     * represented by the terminal frame and stays out of this fade.
     */
    public static float openingCardAlpha(float progress) {
        return tabTargetAlpha(progress);
    }

    /**
     * Opacity of every unselected closing card. All cards use the flying tab's source fade:
     * visible at the start, gone by 33% of the path. A card outside the viewport stays in its
     * slot while only its tab flies back from that slot, but its disappearance must still
     * coincide with the cards that travel together with their tabs. The selected card is
     * represented by the expanding terminal frame and stays out of this fade.
     */
    public static float closingCardAlpha(float progress) {
        return tabSourceAlpha(progress);
    }

    /**
     * Rightward shift of the scrollbar thumb while the overview fades it out. The thumb belongs
     * to the live terminal, which the overview hides in one frame; a flying copy follows this
     * offset so the hand-off reads as the handle sliding out from under the terminal instead of
     * blinking away.
     *
     * <p>One full thumb width: the handle visibly clears the right edge before it fades, which
     * makes the slide read as an exit rather than a small nudge. The closing flight reverses the
     * same travel, so the handle slides back in from the edge.</p>
     */
    public static final float SCROLLBAR_THUMB_SHIFT_DP = 20f;

    /**
     * Fraction of the overview flight by which the thumb has finished its whole exit or return:
     * it has covered the full shift and is fully transparent or fully opaque. The remaining half
     * of the terminal flight is left to the terminal frame, which is the main motion; a handle
     * that kept fading until the very end competed with it.
     */
    public static final float SCROLLBAR_THUMB_MOTION_END = 0.5f;

    /** Opening thumb offset: from rest to {@code shiftPx} right over the first half. */
    public static float openingScrollbarThumbTranslation(float progress, float shiftPx) {
        return scrollbarThumbExitFraction(progress) * shiftPx;
    }

    /** Opening thumb opacity: fully visible at the start, fully transparent at the midpoint. */
    public static float openingScrollbarThumbAlpha(float progress) {
        return 1f - scrollbarThumbExitFraction(progress);
    }

    /** Closing thumb offset: the exact reverse, back to rest by the midpoint. */
    public static float closingScrollbarThumbTranslation(float progress, float shiftPx) {
        return (1f - scrollbarThumbExitFraction(progress)) * shiftPx;
    }

    /** Closing thumb opacity: the exact reverse, fully visible again by the midpoint. */
    public static float closingScrollbarThumbAlpha(float progress) {
        return scrollbarThumbExitFraction(progress);
    }

    /** Progress through the thumb's own shortened flight, clamped to 0..1. */
    private static float scrollbarThumbExitFraction(float progress) {
        if (SCROLLBAR_THUMB_MOTION_END <= 0f) return 1f;
        return clamp01(clamp01(progress) / SCROLLBAR_THUMB_MOTION_END);
    }

    public static int lerp(int start, int end, float progress) {
        final float p = clamp01(progress);
        return Math.round(start + (end - start) * p);
    }

    public static float lerp(float start, float end, float progress) {
        final float p = clamp01(progress);
        return start + (end - start) * p;
    }

    /**
     * Translation of a card that follows its flying tab.
     *
     * <p>{@code anchor} is the card's resting tab coordinate, while {@code source} is the
     * tab's visual starting coordinate. Subtracting the anchor keeps any temporary offset the
     * card already carried at the source (for example the add-reflow hold) instead of
     * collapsing it to zero on the first transition frame.</p>
     */
    public static float cardCompanionTranslation(float anchor, float source, float target,
                                                 float progress) {
        return lerp(source, target, progress) - anchor;
    }

    /**
     * Translation Z for a flying tab that is travelling above the terminal frame. Child Z
     * order wins over insertion order, so a tab with the default Z could disappear under a
     * frame carrying elevation even when it is added later. Keeping the tab one pixel above
     * the frame's maximum elevation makes it stay on top for the whole flight. Overview
     * copies pass zero because they cast no shadow.
     */
    public static float tabGhostZ(float terminalElevation) {
        final float elevation = Float.isNaN(terminalElevation) ? 0f : terminalElevation;
        return Math.max(0f, elevation) + 1f;
    }

    /**
     * Translation Z for a flying tab whose card thumbnail is visible and moving with it.
     *
     * <p>That pair belongs to the grid, not to the terminal that is shrinking or expanding
     * above it. The flight terminal has zero Z and the tab ghosts are appended after it, so a
     * zero Z would still paint the tab on top by insertion order. A negative Z puts the tab
     * and its close cross strictly below the terminal. A tab moving alone, with no thumbnail on
     * screen yet or any more, keeps the old "above the terminal" Z.</p>
     */
    public static float tabGhostZ(boolean thumbnailVisible, float terminalElevation) {
        return thumbnailVisible ? -1f : tabGhostZ(terminalElevation);
    }

    /** Linear ARGB interpolation, including alpha. Progress is clamped once for all channels. */
    public static int blendColor(int start, int end, float progress) {
        final float p = clamp01(progress);
        final int a = mix((start >>> 24) & 0xFF, (end >>> 24) & 0xFF, p);
        final int r = mix((start >>> 16) & 0xFF, (end >>> 16) & 0xFF, p);
        final int g = mix((start >>> 8) & 0xFF, (end >>> 8) & 0xFF, p);
        final int b = mix(start & 0xFF, end & 0xFF, p);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int mix(int start, int end, float clampedProgress) {
        return Math.round(start + (end - start) * clampedProgress);
    }
}
