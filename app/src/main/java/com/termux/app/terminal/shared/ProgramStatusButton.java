package com.termux.app.terminal.shared;

import android.content.Context;
import android.content.res.ColorStateList;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.annotation.Nullable;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.termux.R;

/**
 * Floating key-bar entry point to the OSC 7501 agent sheet.
 *
 * <p>It mirrors the reference {@code AgentsButton}: a robot icon tinted with the most urgent
 * state across all live sessions, a ring while a program is working, a dot for blocked or newly
 * done work, and no button at all once no terminal has records. The host decides visibility
 * because the overview and
 * the floating input panel own the same corner of the screen.</p>
 */
public final class ProgramStatusButton extends FrameLayout {

    private final ImageView mIcon;
    private final View mDot;
    private final CircularProgressIndicator mProgress;

    public ProgramStatusButton(Context context) {
        this(context, null);
    }

    public ProgramStatusButton(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public ProgramStatusButton(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        LayoutInflater.from(context).inflate(R.layout.view_agent_status_button, this, true);
        mIcon = findViewById(R.id.agent_status_icon);
        mDot = findViewById(R.id.agent_status_dot);
        mProgress = findViewById(R.id.agent_status_progress);

        setBackgroundResource(R.drawable.floating_button_background);
        setClickable(true);
        setFocusable(true);
        setContentDescription(context.getString(
                R.string.session_overview_program_status_description));
    }

    /** Apply the most urgent state across every live terminal; {@code null} means neutral. */
    public void setState(@Nullable String state) {
        final int onSurface = MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorOnSurface);
        final int error = MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorError);
        final int primary = MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorPrimary);

        final boolean alarm = "blocked".equals(state) || "error".equals(state);
        mIcon.setImageTintList(ColorStateList.valueOf(alarm ? error : onSurface));

        if ("working".equals(state)) {
            mProgress.setIndicatorColor(primary);
            mProgress.setVisibility(VISIBLE);
        } else {
            mProgress.setVisibility(GONE);
        }

        if ("blocked".equals(state)) {
            mDot.setBackgroundTintList(ColorStateList.valueOf(error));
            mDot.setVisibility(VISIBLE);
        } else if ("done".equals(state)) {
            mDot.setBackgroundTintList(ColorStateList.valueOf(primary));
            mDot.setVisibility(VISIBLE);
        } else {
            mDot.setVisibility(GONE);
        }
    }
}
