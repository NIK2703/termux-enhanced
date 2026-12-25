package com.termux.app.terminal.overview;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.terminal.shared.FloatingShadow;
import com.termux.app.terminal.shared.TabProgressDrawable;
import com.termux.app.terminal.shared.TabStripMetrics;

/**
 * Styling helpers for the tab/close/title ghosts used by overview transitions.
 *
 * <p>They copy the source view's already-resolved paint instead of re-deriving it from the
 * scheme, so the first and last flight frames match the live tab exactly.</p>
 */
public final class OverviewGhostStyle {

    private OverviewGhostStyle() {
    }

    /** Make a flight ghost purely visual: no clicks, focus, or accessibility focus. */
    public static void configureNonInteractive(@NonNull View view) {
        view.setClickable(false);
        view.setFocusable(false);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /**
     * Align a ghost's text insets with the laid-out content rect of the title it represents.
     *
     * <p>The strip title is a child of the pill with its own measured width; the ghost is one
     * text view whose padding must reproduce that width. Deriving the insets from the child's
     * real left and right edges also covers RTL and a close button whose margin changed.</p>
     */
    public static void applyTitleInsets(@NonNull TextView ghost, @NonNull View tab,
                                 @Nullable TextView title,
                                 int fallbackLeft, int fallbackTop,
                                 int fallbackRight, int fallbackBottom) {
        final int left;
        final int right;
        if (title != null && tab.getWidth() > 0 && title.getWidth() > 0) {
            left = Math.max(0, title.getLeft());
            right = Math.max(0, tab.getWidth() - title.getRight());
        } else {
            left = fallbackLeft;
            right = fallbackRight;
        }
        ghost.setPadding(left, fallbackTop, right, fallbackBottom);
    }

    /**
     * Match the ghost title's line count, vertical alignment and font inset to the live card tab.
     * The strip and card titles include font padding, so keeping it avoids a baseline jump when
     * the ghost lands.
     */
    public static void applyTitleMetrics(@NonNull TextView ghost, @NonNull TextView source) {
        ghost.setMaxLines(source.getMaxLines());
        ghost.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        ghost.setIncludeFontPadding(true);
    }

    /** Rebase a close rect from window/content coordinates into a tab's local coordinates. */
    @Nullable
    public static Rect closeLocalRect(@NonNull Rect tabBounds, @Nullable Rect closeBounds) {
        if (closeBounds == null) {
            return null;
        }
        final Rect local = new Rect(closeBounds);
        local.offset(-tabBounds.left, -tabBounds.top);
        return local;
    }

    /** Borrow the already-rendered title so line breaks cannot drift at the same pill width. */
    public static void copyRenderedTitle(@NonNull SessionOverviewTabTitleView ghost,
                                  @Nullable TextView source) {
        if (source == null) {
            return;
        }
        if (source.getText() != null) {
            ghost.setPreRenderedTitle(source.getText());
        }
        ghost.setLineSpacing(source.getLineSpacingExtra(), source.getLineSpacingMultiplier());
        if (source.getTypeface() != null) {
            ghost.setTypeface(source.getTypeface());
        }
    }

    /**
     * Configure one flight ghost's tab surface: base fill, corner radius, the status-bar
     * progress copied from the live source view, and the card-pill chrome.
     *
     * <p>Every ghost goes through this method or {@link #applyPanelTabChrome}, so the progress
     * slice is never reconstructed from a separate colour path.</p>
     */
    public static void applyCardTabChrome(@NonNull View view,
                                          @NonNull TabProgressDrawable background,
                                          @Nullable View source, int baseColor,
                                          float cornerRadius) {
        configureTab(background, source, baseColor, cornerRadius);
        applyCardTabSurface(view, background);
    }

    /** The strip half of {@link #applyCardTabChrome}, including the live stroke and shadow. */
    public static void applyPanelTabChrome(@NonNull View view,
                                           @NonNull TabProgressDrawable background,
                                           @Nullable View source, int baseColor,
                                           float cornerRadius,
                                           @Nullable TabStripMetrics.Ops tabs) {
        configureTab(background, source, baseColor, cornerRadius);
        applyTabSurface(view, background,
                tabs != null ? tabs.getTabStrokeWidthPx() : 0,
                tabs != null ? tabs.getTabStrokeColor() : Color.TRANSPARENT,
                tabs != null ? tabs.getTabElevationPx() : 0,
                tabs != null ? tabs.getTabShadowColor() : Color.TRANSPARENT);
    }

    private static void configureTab(@NonNull TabProgressDrawable background,
                                     @Nullable View source, int baseColor, float cornerRadius) {
        background.setBaseColor(baseColor);
        background.setCornerRadius(cornerRadius);
        background.copyProgressFrom(source != null ? source.getBackground() : null);
    }

    /** Strip a flight ghost back to the overview card pill's chrome-free surface. */
    public static void applyCardTabSurface(@NonNull View view,
                                    @Nullable TabProgressDrawable background) {
        applyTabSurface(view, background, 0, Color.TRANSPARENT, 0, Color.TRANSPARENT);
    }

    public static void applyTabSurface(@NonNull View view,
                                @Nullable TabProgressDrawable background,
                                int strokeWidth, int strokeColor,
                                int elevationPx, int shadowColor) {
        if (background != null) {
            background.setStroke(strokeWidth, strokeColor);
        }
        // The ghost root owns the tab surface. SessionOverviewCardView.Card titles suppress their own background
        // outline, so a strip-style root needs the normal background outline for elevation to
        // paint the tab shadow.
        view.setOutlineProvider(elevationPx > 0 ? ViewOutlineProvider.BACKGROUND : null);
        FloatingShadow.apply(view, elevationPx, shadowColor);
    }

    @NonNull
    private static GradientDrawable newRoundedGhostShape(@NonNull Rect rect) {
        final GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.RECTANGLE);
        shape.setCornerRadius(rect.width() / 2f);
        return shape;
    }

    private static void applyGhostChrome(@NonNull View ghost, @NonNull Rect rect,
                                         int elevationPx, int shadowColor) {
        FloatingShadow.apply(ghost, elevationPx, shadowColor);
        ghost.setLayoutParams(OverviewGhostGeometry.frameParams(rect));
    }

    /**
     * Build one styled copy of the terminal scrollbar thumb. Alpha and translation are driven
     * by the flight; the fill, stroke and shadow match the live handle, including the brighter
     * no-outline look while it is held.
     */
    public static View scrollbarThumbGhost(@NonNull Context context, @NonNull Rect rect,
                                           boolean dragging, int fill, int stroke,
                                           int elevationPx, int shadowColor) {
        final View ghost = new View(context);
        ghost.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        final float density = context.getResources().getDisplayMetrics().density;
        final GradientDrawable shape = newRoundedGhostShape(rect);
        shape.setColor(dragging ? stroke : fill);
        shape.setStroke(dragging ? 0 : Math.max(1, Math.round(0.5f * density)), stroke);
        ghost.setBackground(shape);
        applyGhostChrome(ghost, rect, elevationPx, shadowColor);
        return ghost;
    }

    /**
     * Build one styled copy of the live scroll-to-bottom button. Alpha and translation are
     * driven by the flight exactly like the thumb; the resting fill, stroke, icon tint, padding
     * and shadow match the live button.
     */
    public static View scrollToBottomButtonGhost(@NonNull Context context, @NonNull Rect rect,
                                                 int fill, int stroke, int iconTint,
                                                 int elevationPx, int shadowColor) {
        final ImageView ghost = new ImageView(context);
        ghost.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        final float density = context.getResources().getDisplayMetrics().density;
        final GradientDrawable shape = newRoundedGhostShape(rect);
        shape.setColor(fill);
        shape.setStroke(Math.max(1, Math.round(0.5f * density)), stroke);
        ghost.setBackground(shape);
        final int padding = Math.round(4f * density);
        ghost.setPadding(padding, padding, padding, padding);
        ghost.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ghost.setImageResource(R.drawable.ic_scroll_to_bottom);
        ghost.setColorFilter(iconTint, PorterDuff.Mode.SRC_ATOP);
        applyGhostChrome(ghost, rect, elevationPx, shadowColor);
        return ghost;
    }

    /**
     * Copy the close cross's actual paint from the view it is leaving or landing on. The strip
     * close paints the scheme colour through a colour filter, which wins over its theme tint;
     * the card close has only a tint. Use one path or the other so the two paints are never
     * combined, which would make the icon dimmer than the real cross.
     */
    public static void applyCloseAppearance(@NonNull ImageView ghost,
                                     @Nullable View sourceClose,
                                     int fallbackTint) {
        if (sourceClose instanceof ImageView) {
            final ImageView source = (ImageView) sourceClose;
            final ColorFilter filter = source.getColorFilter();
            if (filter != null) {
                ghost.setImageTintList(null);
                ghost.setColorFilter(filter);
                return;
            }
            final ColorStateList tint = source.getImageTintList();
            if (tint != null) {
                ghost.setColorFilter(null);
                ghost.setImageTintList(tint);
                return;
            }
        }
        ghost.setColorFilter(null);
        ghost.setImageTintList(ColorStateList.valueOf(fallbackTint));
    }

    /** Copy a drawable so a ghost can tint or recolour it without touching the live view. */
    @Nullable
    public static Drawable cloneDrawable(@Nullable Drawable source, @Nullable ColorStateList tint) {
        if (source == null) {
            return null;
        }
        Drawable result = source;
        if (source.getConstantState() != null) {
            result = source.getConstantState().newDrawable();
        }
        result = result.mutate();
        result.setTintList(tint);
        return result;
    }

    /** Read the shadow colour a view is actually using, falling back on older platforms. */
    public static int viewShadowColor(@NonNull View view, int fallback) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            final int ambient = view.getOutlineAmbientShadowColor();
            if (Color.alpha(ambient) > 0) {
                return ambient;
            }
            final int spot = view.getOutlineSpotShadowColor();
            if (Color.alpha(spot) > 0) {
                return spot;
            }
        }
        return fallback;
    }

    /** Read the painted fill of the strip + rather than assuming the scheme's current field. */
    public static int stripPlusFill(@NonNull ImageView source, int fallback) {
        Drawable background = source.getBackground();
        if (background instanceof StateListDrawable) {
            background = ((StateListDrawable) background).getCurrent();
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                && background instanceof GradientDrawable) {
            final ColorStateList color = ((GradientDrawable) background).getColor();
            if (color != null) {
                return color.getDefaultColor();
            }
        }
        return fallback;
    }

    /**
     * Direct replacement for a captured tab-strip + bitmap: copy the button's drawable,
     * background, tint, padding, alpha and floating shadow into a plain {@link ImageView}. The
     * shadow is part of the plus in the live over-terminal strip, so the panel copy and the
     * plain flight must carry it too instead of drawing a flat disc.
     */
    @Nullable
    public static ImageView directTabPlusGhost(@NonNull Context context, @NonNull ImageView source) {
        final ImageView ghost = new ImageView(context);
        ghost.setScaleType(source.getScaleType());
        ghost.setImageDrawable(cloneDrawable(source.getDrawable(), source.getImageTintList()));
        ghost.setImageAlpha(source.getImageAlpha());
        final ColorFilter filter = source.getColorFilter();
        if (filter != null) {
            ghost.setColorFilter(filter);
        }
        final Drawable background = source.getBackground();
        if (background != null) {
            final Drawable backgroundClone = cloneDrawable(background, null);
            if (backgroundClone != null) {
                backgroundClone.setState(source.getDrawableState());
                ghost.setBackground(backgroundClone);
            }
        }
        ghost.setPadding(source.getPaddingLeft(), source.getPaddingTop(),
                source.getPaddingRight(), source.getPaddingBottom());
        ghost.setAlpha(source.getAlpha());
        // The cloned oval background supplies the outline; the elevation and explicit shadow
        // colours supply the same soft lift as the real floating control.
        ghost.setOutlineProvider(source.getOutlineProvider());
        ghost.setElevation(source.getElevation());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ghost.setOutlineAmbientShadowColor(source.getOutlineAmbientShadowColor());
            ghost.setOutlineSpotShadowColor(source.getOutlineSpotShadowColor());
        }
        ghost.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ghost.setClickable(false);
        ghost.setFocusable(false);
        return ghost;
    }
}
