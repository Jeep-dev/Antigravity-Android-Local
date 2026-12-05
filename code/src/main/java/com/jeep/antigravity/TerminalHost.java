package com.jeep.antigravity;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.OverScroller;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.WcWidth;
import com.termux.view.TerminalView;

/**
 * Wraps {@link TerminalView} to provide 120Hz VSync-synced sub-pixel smooth scrolling, instant
 * touch interruption of flings, scroll-position preservation while reading history, and a crisp
 * Material-style scrollbar.
 */
final class TerminalHost extends FrameLayout {
    interface Listener {
        void onTap();
        void onScaleStep(int delta);
        void onScrollStateChanged(boolean scrolledUp, int linesFromBottom);
    }

    private static final int MAX_ALT_STEP_LINES = 5;
    private static final int MAX_TAP_CURSOR_STEPS = 512;
    private static final long SCROLLBAR_HOLD_MS = 900L;
    private static final long SCROLLBAR_FADE_MS = 260L;

    final TerminalView view;
    private final Listener listener;
    private final OverScroller scroller;
    private final GestureDetector gestureDetector;
    private final ScaleGestureDetector scaleDetector;
    private final Paint metricPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scrollBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF scrollBarRect = new RectF();

    /** Sub-pixel vertical offset <= 0 (0 = pinned to bottom, negative = scrolled up into history). */
    private float scrollY;
    private float savedLinesFromBottom;
    private float flingExtraOffset;
    private float altScrollRemainder;
    private float scaleAccum = 1f;
    private boolean followBottom = true;
    private boolean animatingToBottom;
    private boolean lastDragDown;
    private boolean ignoreUntilUp;
    private boolean scaling;
    private boolean multiTouch;
    private boolean flinging;
    private boolean touching;
    private boolean lastReportedUp;
    private int lastReportedLines = -1;
    private int lastKnownRows = -1;
    private int lastKnownCols = -1;

    private int cachedTopOffset;
    private long lastScrollAt;
    private float scrollBarAlpha;
    private final int scrollBarColor;
    private final float scrollBarWidth;
    private final float scrollBarMargin;
    private final float scrollBarMinHeight;

    private final Runnable flingTick = new Runnable() {
        @Override public void run() {
            if (!flinging) return;
            if (scroller.computeScrollOffset()) {
                float nextY = animatingToBottom ? scroller.getCurrY() : scroller.getCurrY() + flingExtraOffset;
                if (animatingToBottom && nextY >= -0.5f) {
                    finishFollowBottom();
                    return;
                }
                setScrollYPx(nextY, true);
                if (!scroller.isFinished()) {
                    postOnAnimation(this);
                    return;
                }
            }
            if (animatingToBottom) {
                finishFollowBottom();
                return;
            }
            flinging = false;
            flingExtraOffset = 0f;
            if (scrollY >= -lineSpacing() * 0.35f) {
                followBottom = true;
                scrollY = 0f;
                savedLinesFromBottom = 0f;
                applyTopRow(0, false);
                notifyScrollListener();
                invalidate();
            }
            lastScrollAt = SystemClock.uptimeMillis();
            postOnAnimation(fadeTick);
        }
    };

    private final Runnable fadeTick = new Runnable() {
        @Override public void run() {
            if (touching || flinging) return;
            long elapsed = SystemClock.uptimeMillis() - lastScrollAt;
            if (elapsed < SCROLLBAR_HOLD_MS) {
                postDelayed(this, SCROLLBAR_HOLD_MS - elapsed);
                return;
            }
            float t = (elapsed - SCROLLBAR_HOLD_MS) / (float) SCROLLBAR_FADE_MS;
            if (t >= 1f) {
                scrollBarAlpha = 0f;
                invalidate();
                return;
            }
            scrollBarAlpha = 1f - t;
            invalidate();
            postOnAnimation(this);
        }
    };

    TerminalHost(Context context, TerminalView view, Listener listener) {
        super(context);
        this.view = view;
        this.listener = listener;
        setWillNotDraw(false);
        setClipChildren(true);
        scroller = new OverScroller(context);
        scrollBarColor = Ui.color(context, R.color.text3);
        scrollBarWidth = Ui.dp(context, 3);
        scrollBarMargin = Ui.dp(context, 2);
        scrollBarMinHeight = Ui.dp(context, 28);

        addView(view, new LayoutParams(-1, -1));
        view.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> onViewLayout());

        gestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override public boolean onSingleTapUp(MotionEvent e) {
                if (view.isSelectingText()) view.stopTextSelectionMode();
                else {
                    view.requestFocus();
                    if (tryMoveCursorToTap(e)) {
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    }
                    listener.onTap();
                }
                return true;
            }

            @Override public void onLongPress(MotionEvent e) {
                if (scaling || multiTouch || view.isSelectingText()) return;
                TerminalEmulator em = view.mEmulator;
                if (em == null) return;
                int linePx = lineSpacing();
                int oldTopRow = view.getTopRow();
                float oldShiftY = currentShiftY();
                int maxRows = activeTranscriptRows();
                int newTopRow = Math.max(-maxRows, Math.min(0, Math.round(scrollY / (float) linePx)));
                flinging = false;
                animatingToBottom = false;
                flingExtraOffset = 0f;
                scroller.forceFinished(true);
                removeCallbacks(flingTick);
                scrollY = newTopRow * (float) linePx;
                savedLinesFromBottom = -scrollY / linePx;
                if (newTopRow < 0) followBottom = false;
                applyTopRow(newTopRow, true);
                notifyScrollListener();
                invalidate();

                float adjustedY = e.getY() - oldShiftY + (oldTopRow - newTopRow) * (float) linePx;
                MotionEvent adjusted = MotionEvent.obtain(e);
                adjusted.setLocation(e.getX(), Math.max(0f, Math.min(Math.max(0, view.getHeight() - 1), adjustedY)));
                ignoreUntilUp = true;
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                view.startTextSelectionMode(adjusted);
                adjusted.recycle();
            }

            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
                TerminalEmulator em = view.mEmulator;
                if (em == null) return true;
                if (em.isAlternateBufferActive()) {
                    handleAlternateScroll(distanceY);
                    return true;
                }
                animatingToBottom = false;
                lastDragDown = distanceY > 0f;
                float targetY = scrollY + distanceY;
                if (distanceY < 0f && targetY < -0.25f) {
                    followBottom = false;
                    setScrollYPx(targetY, true);
                } else if (distanceY > 0f && targetY >= -lineSpacing() * 0.25f) {
                    followBottom = true;
                    setScrollYPx(0f, true);
                } else {
                    setScrollYPx(targetY, true);
                }
                return true;
            }

            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                TerminalEmulator em = view.mEmulator;
                if (em == null || em.isAlternateBufferActive()) return true;
                int maxPx = maxScrollPx();
                if (maxPx <= 0) return true;
                scroller.forceFinished(true);
                flingExtraOffset = 0f;
                int startY = Math.round(scrollY);
                scroller.fling(0, startY, 0, -Math.round(velocityY), 0, 0, -maxPx, 0);
                if (velocityY < 0f && scroller.getFinalY() >= -lineSpacing() * 0.5f) {
                    if (scroller.getFinalY() < 0) {
                        scroller.forceFinished(true);
                        scroller.startScroll(0, startY, 0, -startY, 200);
                    }
                    animatingToBottom = true;
                } else {
                    animatingToBottom = false;
                    if (velocityY > 0f || scrollY < -0.25f) followBottom = false;
                }
                flinging = true;
                removeCallbacks(flingTick);
                postOnAnimation(flingTick);
                return true;
            }
        });

        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                scaling = true;
                scaleAccum = 1f;
                return true;
            }

            @Override public boolean onScale(ScaleGestureDetector detector) {
                scaleAccum *= detector.getScaleFactor();
                if (scaleAccum < 0.9f || scaleAccum > 1.1f) {
                    listener.onScaleStep(scaleAccum > 1f ? 1 : -1);
                    scaleAccum = 1f;
                }
                return true;
            }

            @Override public void onScaleEnd(ScaleGestureDetector detector) {
                scaling = false;
            }
        });
        scaleDetector.setQuickScaleEnabled(false);

        view.setOnTouchListener((v, event) -> handleTouch(event));
    }

    private boolean handleTouch(MotionEvent event) {
        TerminalEmulator em = view.mEmulator;
        if (em == null) return true;
        if (!view.isSelectingText() && em.isMouseTrackingActive()) {
            touching = false;
            ignoreUntilUp = false;
            altScrollRemainder = 0f;
            return false;
        }

        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            ignoreUntilUp = false;
            touching = true;
            flinging = false;
            animatingToBottom = false;
            lastDragDown = false;
            flingExtraOffset = 0f;
            scroller.forceFinished(true);
            removeCallbacks(flingTick);
            removeCallbacks(fadeTick);
            altScrollRemainder = 0f;
            scaling = false;
            multiTouch = false;
            scaleAccum = 1f;
        } else if (ignoreUntilUp) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                ignoreUntilUp = false;
                touching = false;
            }
            return true;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            if (!multiTouch) {
                multiTouch = true;
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                gestureDetector.onTouchEvent(cancel);
                cancel.recycle();
            }
        }

        if (view.isSelectingText()) {
            view.updateFloatingToolbarVisibility(event);
        } else {
            scaleDetector.onTouchEvent(event);
        }
        if (!scaling && !multiTouch && event.getPointerCount() == 1) {
            gestureDetector.onTouchEvent(event);
        }

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            touching = false;
            multiTouch = false;
            ignoreUntilUp = false;
            altScrollRemainder = 0f;
            if (!flinging && lastDragDown && scrollY >= -lineSpacing() * 0.5f) {
                followBottom = true;
                setScrollYPx(0f, false);
            }
            lastDragDown = false;
            if (!flinging && scrollBarAlpha > 0f) {
                lastScrollAt = SystemClock.uptimeMillis();
                postDelayed(fadeTick, SCROLLBAR_HOLD_MS);
            }
        }
        return true;
    }

    private void cancelScrollAnim() {
        flinging = false;
        animatingToBottom = false;
        flingExtraOffset = 0f;
        scroller.forceFinished(true);
        removeCallbacks(flingTick);
    }

    /** Updates font size on TerminalView and caches the exact top baseline offset used by TerminalRenderer. */
    void setTextSizePx(int textSizePx) {
        cancelScrollAnim();
        metricPaint.setTypeface(Typeface.MONOSPACE);
        metricPaint.setAntiAlias(true);
        metricPaint.setTextSize(textSizePx);
        int spacing = (int) Math.ceil(metricPaint.getFontSpacing());
        int ascent = (int) Math.ceil(metricPaint.ascent());
        cachedTopOffset = Math.max(0, spacing + ascent);
        view.setTextSize(textSizePx);
        TerminalEmulator em = view.mEmulator;
        if (em != null) {
            lastKnownRows = em.mRows;
            lastKnownCols = em.mColumns;
            if (!em.isAlternateBufferActive() && !followBottom && savedLinesFromBottom > 0.25f) {
                setScrollYPx(-savedLinesFromBottom * lineSpacing(), false);
            } else {
                followBottom = true;
                scrollY = 0f;
                savedLinesFromBottom = 0f;
                applyTopRow(0, true);
                notifyScrollListener();
            }
        } else {
            view.invalidate();
        }
        invalidate();
    }

    /** Called by TerminalActivity on session output instead of calling view.onScreenUpdated() bare. */
    void onSessionTextChanged() {
        TerminalEmulator em = view.mEmulator;
        if (em == null) {
            view.onScreenUpdated();
            return;
        }
        int scrolledOut = em.getScrollCounter();
        view.onScreenUpdated();
        if (em.isAlternateBufferActive()) {
            resetToBottom();
            return;
        }
        if (view.isSelectingText()) {
            int linePx = lineSpacing();
            int topRow = view.getTopRow();
            scrollY = topRow * (float) linePx;
            savedLinesFromBottom = -scrollY / linePx;
            followBottom = topRow == 0;
            notifyScrollListener();
            invalidate();
            return;
        }
        if (animatingToBottom) {
            // Heading back to the live bottom: keep animating cleanly toward 0 without being pushed back by new output.
            setScrollYPx(scrollY, false);
            return;
        }
        if (!followBottom) {
            float deltaPx = -scrolledOut * (float) lineSpacing();
            if (flinging) flingExtraOffset += deltaPx;
            setScrollYPx(scrollY + deltaPx, false);
        } else {
            scrollY = 0f;
            savedLinesFromBottom = 0f;
            applyTopRow(0, false);
            notifyScrollListener();
        }
        invalidate();
    }

    private void finishFollowBottom() {
        flinging = false;
        animatingToBottom = false;
        flingExtraOffset = 0f;
        scroller.forceFinished(true);
        removeCallbacks(flingTick);
        followBottom = true;
        scrollY = 0f;
        savedLinesFromBottom = 0f;
        applyTopRow(0, false);
        notifyScrollListener();
        invalidate();
        lastScrollAt = SystemClock.uptimeMillis();
        postOnAnimation(fadeTick);
    }

    void resetToBottom() {
        flinging = false;
        animatingToBottom = false;
        flingExtraOffset = 0f;
        scroller.forceFinished(true);
        removeCallbacks(flingTick);
        followBottom = true;
        scrollY = 0f;
        savedLinesFromBottom = 0f;
        applyTopRow(0, true);
        notifyScrollListener();
        invalidate();
    }

    void scrollToBottom(boolean animate) {
        if (!animate || Math.abs(scrollY) < 1f) {
            resetToBottom();
            return;
        }
        scroller.forceFinished(true);
        flingExtraOffset = 0f;
        int start = Math.round(scrollY);
        scroller.startScroll(0, start, 0, -start, 220);
        animatingToBottom = true;
        flinging = true;
        removeCallbacks(flingTick);
        postOnAnimation(flingTick);
    }

    void pageBy(float screenFraction) {
        TerminalEmulator em = view.mEmulator;
        if (em == null) return;
        if (em.isAlternateBufferActive()) {
            view.handleKeyCode(screenFraction < 0 ? KeyEvent.KEYCODE_PAGE_UP : KeyEvent.KEYCODE_PAGE_DOWN, 0);
            return;
        }
        int maxPx = maxScrollPx();
        if (maxPx <= 0) return;
        float deltaPx = screenFraction * Math.max(lineSpacing(), getHeight());
        float base = flinging && !scroller.isFinished() ? scroller.getFinalY() + flingExtraOffset : scrollY;
        float target = Math.max(-maxPx, Math.min(0f, base + deltaPx));
        if (screenFraction > 0f && target >= -lineSpacing() * 0.5f) target = 0f;
        int start = Math.round(scrollY);
        int dy = Math.round(target - start);
        if (dy == 0) {
            if (target == 0f) resetToBottom();
            return;
        }
        scroller.forceFinished(true);
        flingExtraOffset = 0f;
        animatingToBottom = target == 0f;
        if (!animatingToBottom) followBottom = false;
        scroller.startScroll(0, start, 0, dy, 220);
        flinging = true;
        removeCallbacks(flingTick);
        postOnAnimation(flingTick);
    }

    boolean isScrolledUp() {
        return !followBottom;
    }

    /**
     * Moves the shell cursor horizontally to the tapped character when tapping within the current
     * wrapped logical command line on the main screen buffer (leaves alternate-screen apps like
     * Vim/Nano and mouse-tracking apps untouched).
     */
    private boolean tryMoveCursorToTap(MotionEvent e) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || view.mRenderer == null) return false;
        if (!followBottom || view.getTopRow() != 0 || Math.abs(scrollY) >= 1f) return false;
        if (em.isAlternateBufferActive() || em.isMouseTrackingActive() || !em.isCursorEnabled()) return false;

        int[] colAndRow = view.getColumnAndRow(e, false);
        if (colAndRow == null || colAndRow.length < 2) return false;
        int tapCol = Math.max(0, colAndRow[0]);
        int tapRow = colAndRow[1];
        if (tapRow < 0 || tapRow >= em.mRows) return false;

        int delta = computeTapCursorDelta(
                em.getScreen(), em.mRows, em.mColumns,
                em.getCursorRow(), em.getCursorCol(),
                tapRow, tapCol);
        if (delta == 0) return false;

        int keyCode = delta < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
        int steps = Math.min(MAX_TAP_CURSOR_STEPS, Math.abs(delta));
        for (int i = 0; i < steps; i++) {
            view.handleKeyCode(keyCode, 0);
        }
        return true;
    }

    /**
     * Computes signed horizontal cursor steps (negative = LEFT, positive = RIGHT) from
     * {@code (cursorRow, cursorCol)} to {@code (tapRow, tapCol)} across a wrapped logical line,
     * accounting for wide CJK glyphs and wide-char wrap padding cells.
     */
    static int computeTapCursorDelta(TerminalBuffer screen, int rows, int cols,
                                     int cursorRow, int cursorCol,
                                     int tapRow, int tapCol) {
        if (screen == null || rows <= 0 || cols <= 0) return 0;
        if (cursorRow < 0 || cursorRow >= rows || tapRow < 0 || tapRow >= rows) return 0;
        int clampedTapCol = Math.max(0, tapCol);
        int clampedCursorCol = Math.max(0, Math.min(cols, cursorCol));

        int startRow = cursorRow;
        while (startRow > 0 && isLineWrapped(screen, startRow - 1)) {
            startRow--;
        }
        int endRow = cursorRow;
        while (endRow < rows - 1 && isLineWrapped(screen, endRow)) {
            endRow++;
        }
        if (tapRow < startRow || tapRow > endRow) return 0;

        TerminalRow lastLine = rowAt(screen, endRow);
        int endRowLimitCol = Math.max(
                lastNonSpaceEndCol(lastLine, cols),
                cursorRow == endRow ? clampedCursorCol : 0);

        int idx = 0;
        int cursorIdx = -1;
        int targetIdx = -1;

        for (int r = startRow; r <= endRow; r++) {
            boolean wrapped = r < endRow;
            TerminalRow line = (r == endRow) ? lastLine : rowAt(screen, r);
            int rowColLimit = wrapped ? cols : endRowLimitCol;
            boolean dropLastPaddingSpace = wrapped && firstCellWidth(rowAt(screen, r + 1)) == 2;

            char[] text = line.mText;
            int used = line.getSpaceUsed();
            int col = 0;
            int i = 0;
            while (i < used && col < rowColLimit) {
                int cp = Character.codePointAt(text, i, used);
                i += Character.charCount(cp);
                int w = WcWidth.width(cp);
                if (w <= 0) continue;

                if (dropLastPaddingSpace && col == cols - 1 && w == 1 && cp == ' ') {
                    if (r == cursorRow && cursorIdx < 0 && clampedCursorCol >= col) cursorIdx = idx;
                    if (r == tapRow && targetIdx < 0 && clampedTapCol >= col) targetIdx = idx;
                    break;
                }

                if (r == cursorRow && cursorIdx < 0 && clampedCursorCol >= col && clampedCursorCol < col + w) {
                    cursorIdx = idx;
                }
                if (r == tapRow && targetIdx < 0 && clampedTapCol >= col && clampedTapCol < col + w) {
                    targetIdx = idx;
                }
                idx++;
                col += w;
            }

            if (r == cursorRow && cursorIdx < 0) cursorIdx = idx;
            if (r == tapRow && targetIdx < 0) targetIdx = idx;
        }

        if (cursorIdx < 0 || targetIdx < 0) return 0;
        return targetIdx - cursorIdx;
    }

    private static TerminalRow rowAt(TerminalBuffer screen, int externalRow) {
        return screen.allocateFullLineIfNecessary(screen.externalToInternalRow(externalRow));
    }

    private static boolean isLineWrapped(TerminalBuffer screen, int externalRow) {
        rowAt(screen, externalRow);
        return screen.getLineWrap(externalRow);
    }

    private static int firstCellWidth(TerminalRow row) {
        char[] text = row.mText;
        int used = row.getSpaceUsed();
        int i = 0;
        while (i < used) {
            int cp = Character.codePointAt(text, i, used);
            i += Character.charCount(cp);
            int w = WcWidth.width(cp);
            if (w > 0) return w;
        }
        return 0;
    }

    private static int lastNonSpaceEndCol(TerminalRow row, int cols) {
        char[] text = row.mText;
        int used = row.getSpaceUsed();
        int col = 0;
        int endCol = 0;
        int i = 0;
        while (i < used && col < cols) {
            int cp = Character.codePointAt(text, i, used);
            i += Character.charCount(cp);
            int w = WcWidth.width(cp);
            if (w <= 0) continue;
            if (cp != ' ') endCol = Math.min(cols, col + w);
            col += w;
        }
        return endCol;
    }

    private void onViewLayout() {
        TerminalEmulator em = view.mEmulator;
        if (em == null) return;
        if (em.mRows == lastKnownRows && em.mColumns == lastKnownCols) return;
        cancelScrollAnim();
        lastKnownRows = em.mRows;
        lastKnownCols = em.mColumns;
        if (em.isAlternateBufferActive() || followBottom || savedLinesFromBottom <= 0.25f) {
            followBottom = true;
            scrollY = 0f;
            savedLinesFromBottom = 0f;
            applyTopRow(0, true);
        } else {
            setScrollYPx(-savedLinesFromBottom * lineSpacing(), false);
        }
        notifyScrollListener();
        invalidate();
    }

    private void handleAlternateScroll(float distanceY) {
        int linePx = lineSpacing();
        altScrollRemainder += distanceY;
        int steps = (int) (altScrollRemainder / linePx);
        if (steps == 0) return;
        altScrollRemainder -= steps * linePx;
        int clamped = Math.max(-MAX_ALT_STEP_LINES, Math.min(MAX_ALT_STEP_LINES, steps));
        int key = clamped < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
        int count = Math.abs(clamped);
        for (int i = 0; i < count; i++) view.handleKeyCode(key, 0);
    }

    private void applyTopRow(int topRow, boolean forceInvalidate) {
        int prev = view.getTopRow();
        view.setTopRow(topRow);
        if (forceInvalidate || prev != topRow) {
            view.invalidate();
        }
    }

    private void setScrollYPx(float targetY, boolean showBar) {
        int linePx = lineSpacing();
        int maxPx = maxScrollPx();
        if (maxPx <= 0) {
            followBottom = true;
        }
        float clamped = Math.max(-maxPx, Math.min(0f, targetY));
        if (clamped > -0.25f) clamped = 0f;
        scrollY = clamped;
        savedLinesFromBottom = -scrollY / linePx;

        int maxRows = activeTranscriptRows();
        int rawRow = view.isSelectingText()
                ? (int) Math.round(clamped / (double) linePx)
                : (int) Math.floor(clamped / (double) linePx);
        int topRow = clamped == 0f ? 0 : Math.max(-maxRows, Math.min(0, rawRow));
        applyTopRow(topRow, false);
        if (showBar && maxPx > 0) {
            scrollBarAlpha = 1f;
            lastScrollAt = SystemClock.uptimeMillis();
            removeCallbacks(fadeTick);
            if (!touching && !flinging) postDelayed(fadeTick, SCROLLBAR_HOLD_MS);
        }
        notifyScrollListener();
        invalidate();
    }

    private void notifyScrollListener() {
        int linePx = lineSpacing();
        boolean up = !followBottom && !animatingToBottom && scrollY < -linePx * 0.35f;
        int lines = Math.max(0, Math.round(-scrollY / linePx));
        if (up != lastReportedUp || (up && lines != lastReportedLines)) {
            lastReportedUp = up;
            lastReportedLines = lines;
            listener.onScrollStateChanged(up, lines);
        }
    }

    private int lineSpacing() {
        return view.mRenderer != null ? Math.max(1, view.mRenderer.getFontLineSpacing()) : 1;
    }

    private int activeTranscriptRows() {
        TerminalEmulator em = view.mEmulator;
        return em == null ? 0 : em.getScreen().getActiveTranscriptRows();
    }

    private int maxScrollPx() {
        return activeTranscriptRows() * lineSpacing();
    }

    private float currentShiftY() {
        TerminalEmulator em = view.mEmulator;
        if (em == null || view.isSelectingText() || em.isAlternateBufferActive()) return 0f;
        int topRow = view.getTopRow();
        if (topRow >= 0) return 0f;
        int linePx = lineSpacing();
        float shift = topRow * (float) linePx - scrollY;
        return shift > -0.01f ? 0f : Math.max(-(linePx - 0.01f), shift);
    }

    @Override protected void onDetachedFromWindow() {
        cancelScrollAnim();
        touching = false;
        removeCallbacks(fadeTick);
        super.onDetachedFromWindow();
    }

    @Override public void onDescendantInvalidated(View child, View target) {
        super.onDescendantInvalidated(child, target);
        if (view.getTopRow() < 0 || scrollBarAlpha > 0.01f) invalidate();
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        TerminalEmulator em = view.mEmulator;
        int topRow = view.getTopRow();
        boolean customScrollRender = em != null
                && view.mRenderer != null
                && !view.isSelectingText()
                && !em.isAlternateBufferActive()
                && topRow < 0;
        if (!customScrollRender) {
            super.dispatchDraw(canvas);
        } else {
            float shiftY = currentShiftY();
            int linePx = lineSpacing();
            float seamY = em.mRows * (float) linePx + cachedTopOffset + shiftY;
            int save = canvas.save();
            // Clip top at cachedTopOffset to match TerminalRenderer's resting top margin without popping at scrollY == 0.
            canvas.clipRect(0f, cachedTopOffset, getWidth(), Math.min(getHeight(), seamY));
            canvas.translate(0f, shiftY);
            super.dispatchDraw(canvas);
            canvas.restoreToCount(save);

            if (seamY < getHeight()) {
                int needed = Math.max(1, (int) Math.ceil((getHeight() - seamY) / (double) linePx));
                int rowsBelow = Math.min(Math.min(needed, -topRow), em.mRows);
                if (rowsBelow > 0) {
                    int save2 = canvas.save();
                    canvas.clipRect(0f, Math.max(cachedTopOffset, seamY), getWidth(), getHeight());
                    canvas.translate(0f, shiftY + rowsBelow * (float) linePx);
                    view.mRenderer.render(em, canvas, topRow + rowsBelow, -1, -1, -1, -1);
                    canvas.restoreToCount(save2);
                }
            }
        }
        drawScrollBar(canvas);
    }

    private void drawScrollBar(Canvas canvas) {
        if (scrollBarAlpha <= 0.01f) return;
        int maxPx = maxScrollPx();
        int h = getHeight();
        if (maxPx <= 0 || h <= 0) return;
        float totalPx = h + maxPx;
        float thumbH = Math.max(scrollBarMinHeight, h * (h / totalPx));
        float progress = 1f + scrollY / maxPx;
        float top = Math.max(scrollBarMargin, Math.min(h - thumbH - scrollBarMargin, progress * (h - thumbH - scrollBarMargin * 2) + scrollBarMargin));
        float right = getWidth() - scrollBarMargin;
        float left = right - scrollBarWidth;
        int alpha = Math.round(145 * scrollBarAlpha);
        scrollBarPaint.setColor((scrollBarColor & 0x00FFFFFF) | (alpha << 24));
        scrollBarRect.set(left, top, right, top + thumbH);
        float r = scrollBarWidth * 0.5f;
        canvas.drawRoundRect(scrollBarRect, r, r, scrollBarPaint);
    }
}
