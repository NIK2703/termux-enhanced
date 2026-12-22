package com.termux.view.textselection;

import android.annotation.SuppressLint;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowManager;
import android.widget.PopupWindow;

import com.termux.view.R;
import com.termux.view.TerminalView;
import com.termux.view.support.PopupWindowCompatGingerbread;

@SuppressLint("ViewConstructor")
public class TextSelectionHandleView extends View {
    private final TerminalView terminalView;
    private PopupWindow mHandle;
    private final CursorController mCursorController;

    private Drawable mHandleLeftDrawable;
    private Drawable mHandleRightDrawable;
    private Drawable mHandleDrawable;

    private boolean mIsDragging;

    final int[] mTempCoords = new int[2];
    Rect mTempRect;

    private int mPointX;
    private int mPointY;
    private float mTouchToWindowOffsetX;
    private float mTouchToWindowOffsetY;
    private float mHotspotX;
    private float mHotspotY;
    private float mTouchOffsetY;
    private int mLastParentX;
    private int mLastParentY;

    private int mHandleHeight;
    private int mHandleWidth;

    private final int mInitialOrientation;
    private int mOrientation;

    public static final int LEFT = 0;
    public static final int RIGHT = 2;

    private long mLastTime;

    public TextSelectionHandleView(TerminalView terminalView, CursorController cursorController, int initialOrientation) {
        super(terminalView.getContext());
        this.terminalView = terminalView;
        mCursorController = cursorController;
        mInitialOrientation = initialOrientation;

        mHandleLeftDrawable = getContext().getDrawable(R.drawable.text_select_handle_left_material);
        mHandleRightDrawable = getContext().getDrawable(R.drawable.text_select_handle_right_material);

        setOrientation(mInitialOrientation);
    }

    private void initHandle() {
        mHandle = new PopupWindow(terminalView.getContext(), null,
            android.R.attr.textSelectHandleWindowStyle);
        mHandle.setSplitTouchEnabled(true);
        mHandle.setClippingEnabled(false);
        mHandle.setWidth(ViewGroup.LayoutParams.WRAP_CONTENT);
        mHandle.setHeight(ViewGroup.LayoutParams.WRAP_CONTENT);
        mHandle.setBackgroundDrawable(null);
        mHandle.setAnimationStyle(0);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            mHandle.setWindowLayoutType(WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL);
            mHandle.setEnterTransition(null);
            mHandle.setExitTransition(null);
        } else {
            PopupWindowCompatGingerbread.setWindowLayoutType(mHandle, WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL);
        }
        mHandle.setContentView(this);
    }

    /**
     * Tint the left and right selection-handle drawables to {@code color} so they follow the
     * active terminal colour scheme instead of the static drawable colour.
     */
    public void setHandleColor(int color) {
        mHandleLeftDrawable = mHandleLeftDrawable.mutate();
        mHandleRightDrawable = mHandleRightDrawable.mutate();
        mHandleLeftDrawable.setTint(color);
        mHandleRightDrawable.setTint(color);
        if (mHandleDrawable != null) {
            mHandleDrawable.setTint(color);
            invalidate();
        }
    }

    public void setOrientation(int orientation) {
        mOrientation = orientation;
        int handleWidth = 0;
        switch (orientation) {
            case LEFT: {
                mHandleDrawable = mHandleLeftDrawable;
                handleWidth = mHandleDrawable.getIntrinsicWidth();
                mHotspotX = (handleWidth * 3) / (float) 4;
                break;
            }

            case RIGHT: {
                mHandleDrawable = mHandleRightDrawable;
                handleWidth = mHandleDrawable.getIntrinsicWidth();
                mHotspotX = handleWidth / (float) 4;
                break;
            }
            default: break;
        }

        mHandleHeight = mHandleDrawable.getIntrinsicHeight();

        mHandleWidth = handleWidth;
        mTouchOffsetY = -mHandleHeight * 0.3f;
        mHotspotY = 0;
        invalidate();
    }

    public void show() {
        if (!isPositionVisible()) {
            hide();
            return;
        }

        // We remove handle from its parent first otherwise the following exception may be thrown
        // java.lang.IllegalStateException: The specified child already has a parent. You must call removeView() on the child's parent first.
        removeFromParent();

        initHandle();
        invalidate();

        final int[] coords = terminalWindowCoords();
        coords[0] += mPointX;
        coords[1] += mPointY;

        if (mHandle != null)
        {
            mHandle.showAtLocation(terminalView, 0, coords[0], coords[1]);
        }
    }

    public void hide() {
        mIsDragging = false;

        if (mHandle != null) {
            mHandle.dismiss();

            // We remove handle from its parent, otherwise it may still be shown in some cases even after the dismiss call
            removeFromParent();
            mHandle = null;
        }
        invalidate();
    }

    public void removeFromParent() {
        if (!isParentNull()) {
            ((ViewGroup)this.getParent()).removeView(this);
        }
    }

    public void positionAtCursor(final int cx, final int cy, boolean forceOrientationCheck) {
        positionAtCursor(cx, cy, terminalView.getRenderedTopRow(), forceOrientationCheck);
    }

    public void positionAtCursor(final int cx, final int cy, final int topRow, boolean forceOrientationCheck) {
        int x = terminalView.getPointX(cx);
        int y = terminalView.getPointYForTopRow(cy + 1, topRow);
        moveTo(x, y, forceOrientationCheck);
    }

    private void moveTo(int x, int y, boolean forceOrientationCheck) {
        float oldHotspotX = mHotspotX;
        checkChangedOrientation(x, forceOrientationCheck);
        mPointX = (int) (x - (isShowing() ? oldHotspotX : mHotspotX));
        mPointY = y;

        if (isPositionVisible()) {
            int[] coords = null;

            if (isShowing()) {
                coords = terminalWindowCoords();
                if (mHandle != null)
                {
                    mHandle.update(coords[0] + mPointX, coords[1] + mPointY, getWidth(), getHeight());
                }
            } else {
                show();
            }

            if (mIsDragging) {
                if (coords == null) {
                    coords = terminalWindowCoords();
                }
                if (coords[0] != mLastParentX || coords[1] != mLastParentY) {
                    mTouchToWindowOffsetX += coords[0] - mLastParentX;
                    mTouchToWindowOffsetY += coords[1] - mLastParentY;
                    mLastParentX = coords[0];
                    mLastParentY = coords[1];
                }
            }
        } else {
            hide();
        }
    }

    public void changeOrientation(int orientation) {
        if (mOrientation != orientation) {
            setOrientation(orientation);
        }
    }

    /** Terminal view origin in window coordinates, written into {@link #mTempCoords}. */
    private int[] terminalWindowCoords() {
        final int[] coords = mTempCoords;
        terminalView.getLocationInWindow(coords);
        return coords;
    }

    private void checkChangedOrientation(int posX, boolean force) {
        if (!mIsDragging && !force) {
            return;
        }
        long millis = SystemClock.uptimeMillis();
        if (millis - mLastTime < 50 && !force) {
            return;
        }
        mLastTime = millis;

        if (!updateVisibleClip(terminalView.getLeft(), terminalView.getTop(),
                terminalView.getWidth(), terminalView.getHeight())) {
            return;
        }
        final Rect clip = mTempRect;

        if (posX - mHandleWidth < clip.left) {
            changeOrientation(RIGHT);
        } else if (posX + mHandleWidth > clip.right) {
            changeOrientation(LEFT);
        } else {
            changeOrientation(mInitialOrientation);
        }
    }

    /**
     * Fill {@link #mTempRect} with the terminal view's visible rect (in window coordinates),
     * inset by padding, via the parent's {@code getChildVisibleRect}.
     *
     * @return false when there is no parent or the rect could not be computed (callers bail out).
     */
    private boolean updateVisibleClip(int left, int top, int right, int bottom) {
        if (mTempRect == null) {
            mTempRect = new Rect();
        }
        final Rect clip = mTempRect;
        clip.left = left + terminalView.getPaddingLeft();
        clip.top = top + terminalView.getPaddingTop();
        clip.right = right - terminalView.getPaddingRight();
        clip.bottom = bottom - terminalView.getPaddingBottom();

        final ViewParent parent = terminalView.getParent();
        return parent != null && parent.getChildVisibleRect(terminalView, clip, null);
    }

    private boolean isPositionVisible() {
        // Always show a dragging handle.
        if (mIsDragging) {
            return true;
        }

        final TerminalView hostView = terminalView;
        if (!updateVisibleClip(0, 0, hostView.getWidth(), hostView.getHeight())) {
            return false;
        }
        final Rect clip = mTempRect;

        final int[] coords = terminalWindowCoords();
        final int posX = coords[0] + mPointX + (int) mHotspotX;
        final int posY = coords[1] + mPointY + (int) mHotspotY;

        return posX >= clip.left && posX <= clip.right &&
            posY >= clip.top && posY <= clip.bottom;
    }

    @Override
    public void onDraw(Canvas c) {
        final int width = mHandleDrawable.getIntrinsicWidth();
        int height = mHandleDrawable.getIntrinsicHeight();
        mHandleDrawable.setBounds(0, 0, width, height);
        mHandleDrawable.draw(c);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        terminalView.updateFloatingToolbarVisibility(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                startDrag(event);
                break;
            case MotionEvent.ACTION_MOVE:
                continueDrag(event);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                stopDrag();
                break;
            default: break;
        }
        return true;
    }

    /**
     * Start a drag whose pointer is not on this handle view, such as the finger that began a
     * long press on the terminal. The pointer sits directly on the terminal text, so there is
     * no touch-to-handle offset to preserve.
     */
    public void startExternalDrag() {
        mIsDragging = true;
    }

    /**
     * Put this handle under a pointer that is on the terminal view. Unlike a direct handle
     * drag, the event coordinates are already the finger's position on the text, so they map
     * straight to the handle position without any stored offset.
     */
    public void dragExternalTo(MotionEvent event) {
        mCursorController.updatePosition(this, Math.round(event.getX()), Math.round(event.getY()));
    }

    /** Finish a drag started with {@link #startExternalDrag()}. */
    public void stopExternalDrag() {
        stopDrag();
    }

    private void startDrag(MotionEvent event) {
        final float rawX = event.getRawX();
        final float rawY = event.getRawY();
        mTouchToWindowOffsetX = rawX - mPointX;
        mTouchToWindowOffsetY = rawY - mPointY;
        final int[] coords = terminalWindowCoords();
        mLastParentX = coords[0];
        mLastParentY = coords[1];
        mIsDragging = true;
        mCursorController.onHandleDragStarted(this);
    }

    private void continueDrag(MotionEvent event) {
        final float rawX = event.getRawX();
        final float rawY = event.getRawY();

        final float newPosX = rawX - mTouchToWindowOffsetX + mHotspotX;
        final float newPosY = rawY - mTouchToWindowOffsetY + mHotspotY + mTouchOffsetY;

        mCursorController.updatePosition(this, Math.round(newPosX), Math.round(newPosY));
    }

    private void stopDrag() {
        boolean wasDragging = mIsDragging;
        mIsDragging = false;
        if (wasDragging) {
            mCursorController.onHandleDragStopped(this);
        }
    }

    @Override
    public void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(mHandleDrawable.getIntrinsicWidth(),
            mHandleDrawable.getIntrinsicHeight());
    }

    public int getHandleHeight() {
        return mHandleHeight;
    }

    public boolean isShowing() {
        if (mHandle != null)
        {
            return mHandle.isShowing();
        }
        else
        {
            return false;
        }
    }

    public boolean isParentNull() {
        return this.getParent() == null;
    }

    public boolean isDragging() {
        return mIsDragging;
    }

}
