package dev.lampara.spike;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ScrollView;

/**
 * The output's scroll view.
 *
 * <ul>
 *   <li>Follows new output to the bottom by default.</li>
 *   <li>Scrolling up pauses following. While nothing is printing, earlier output stays put to be
 *       read (the jump button returns to the end). New output brings the view back to the
 *       newest line, unless a finger is on the screen: hold it there to read while a command
 *       prints.</li>
 *   <li>Two fingers dragging scroll four times as far, to move through long output quickly.</li>
 * </ul>
 */
final class TerminalScroll extends ScrollView {
    interface Listener {
        void onFollowingChanged(boolean following);
    }

    private static final int FAST = 4;

    private boolean following = true;
    private boolean touching;
    /** When the last finger lifted; a fling may still be moving the view for a moment. */
    private long liftedAt;
    private float twoFingerY = Float.NaN;
    /** A two-finger drag happened in this gesture. */
    private boolean multi;
    private Listener listener;

    TerminalScroll(Context c) {
        super(c);
    }

    void setListener(Listener l) {
        listener = l;
    }

    boolean isFollowing() {
        return following;
    }

    /** Jumps to the newest output and keeps following it. */
    void follow() {
        setFollowing(true);
        toBottom();
        requestLayout(); // and again once any text added this frame is laid out
    }

    /** Grace after a finger lifts, so new output doesn't cut a fling short. */
    private static final long FLING_MS = 600;

    /**
     * Called after output is appended: the layout it triggers pins the view to the bottom.
     * New output also ends a pause, unless the reader is holding the screen (or flinging).
     */
    void onContentAdded() {
        if (!following && !touching
                && android.os.SystemClock.uptimeMillis() - liftedAt > FLING_MS) {
            setFollowing(true);
        }
        if (following) requestLayout();
    }

    private void toBottom() {
        View child = getChildAt(0);
        if (child != null) scrollTo(0, Math.max(0, child.getBottom() - getHeight()));
    }

    private boolean atBottom() {
        View child = getChildAt(0);
        return child == null || child.getBottom() - (getHeight() + getScrollY()) < Theme.dp(getContext(), 24);
    }

    private void setFollowing(boolean f) {
        if (f == following) return;
        following = f;
        if (listener != null) listener.onFollowingChanged(f);
    }

    /**
     * Following is applied after every layout, when the new text's height is known. (Scrolling
     * from a posted callback could run before the layout and stop one chunk short of the end.)
     * Covers new output, the keyboard opening, and rotation alike.
     */
    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (following) toBottom();
    }

    /** The text never moves the view (e.g. to its selection cursor); only the reader does. */
    @Override
    public boolean requestChildRectangleOnScreen(View child, android.graphics.Rect rect, boolean immediate) {
        return touching && super.requestChildRectangleOnScreen(child, rect, immediate);
    }

    @Override
    protected void onScrollChanged(int l, int t, int oldl, int oldt) {
        super.onScrollChanged(l, t, oldl, oldt);
        if (atBottom()) setFollowing(true);
        // Only a finger pauses following (a fling continues a drag that already paused it).
        else if (touching) setFollowing(false);
        else if (following) post(() -> { if (following && !touching) toBottom(); });
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) touching = true;
        boolean handled = super.dispatchTouchEvent(e);
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            touching = false;
            liftedAt = android.os.SystemClock.uptimeMillis();
            multi = false;
            twoFingerY = Float.NaN;
        }
        return handled;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        if (e.getPointerCount() >= 2) return true; // two fingers: ours, for fast scrolling
        return super.onInterceptTouchEvent(e);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getPointerCount() >= 2) {
            multi = true;
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_MOVE) {
                float y = averageY(e);
                // The event that made us intercept never reaches here; start from the first move.
                if (!Float.isNaN(twoFingerY)) scrollBy(0, Math.round((twoFingerY - y) * FAST));
                twoFingerY = y;
            } else if (a == MotionEvent.ACTION_POINTER_DOWN || a == MotionEvent.ACTION_POINTER_UP) {
                twoFingerY = Float.NaN; // finger set changed: re-anchor on the next move
            }
            return true;
        }
        if (multi) {
            // Back to one finger after a two-finger drag: stay put until the hand lifts.
            return true;
        }
        return super.onTouchEvent(e);
    }

    private static float averageY(MotionEvent e) {
        float sum = 0;
        int n = Math.min(2, e.getPointerCount());
        for (int i = 0; i < n; i++) sum += e.getY(i);
        return sum / n;
    }
}
