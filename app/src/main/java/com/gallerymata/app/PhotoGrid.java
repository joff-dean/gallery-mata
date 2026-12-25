package com.gallerymata.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.net.Uri;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.BaseAdapter;
import android.widget.GridView;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Gallery grid. Long-press starts selecting; keep dragging to sweep over more pictures.
 * While selecting, a sideways drag sweeps right away and an up or down drag still scrolls.
 * Pinching changes how many pictures fit in a row.
 * The scroll handle only reacts to being dragged: Android's own fast scroller takes every
 * touch near the right edge, which made the last column hard to tap.
 */
final class PhotoGrid extends GridView {
    interface Listener {
        void onSelectionChanged();
        void onOpen(MediaItem item);
        void onColumnsChanged(int columns);
    }

    private final Thumbnails thumbnails;
    private final Listener listener;
    private final List<MediaItem> items = new ArrayList<>();
    private final Set<Uri> selected = new LinkedHashSet<>();
    private Set<Uri> beforeDrag;
    private int anchor = -1;
    private int dragPosition = -1;
    /** False when the sweep started on a selected picture, so it deselects. */
    private boolean adding;
    /** True until the current touch turns out to be a sweep or a scroll. */
    private boolean undecided;
    private final int touchSlop;
    static final int DEFAULT_COLUMNS = 4;
    private static final int MIN_COLUMNS = 2;
    private static final int MAX_COLUMNS = 10;
    /** Up to this many columns, the usual small thumbnails would look blurred. */
    private static final int SHARP_COLUMNS = 3;
    /** How far past the current size a pinch must go, so the grid does not flicker between two. */
    private static final float PINCH_STEP = 0.6f;
    private static final int HANDLE_VISIBLE_MS = 1200;
    /** Pictures per row in portrait; wider windows show proportionally more. */
    private int columns;
    private boolean pinching;
    private float pinchSpan;
    private int pinchColumns;
    private int pinchItem;
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int handleWidth;
    private final int handleHeight;
    private final int handleTouchWidth;
    private final Runnable hideHandle = () -> {
        handleVisible = false;
        invalidate();
    };
    private boolean handleVisible;
    private boolean touchedHandle;
    private boolean draggingHandle;
    private float handleGrab;
    private float handleDragTop;
    private int lastFirst;
    private int lastTop;
    private float downX;
    private float downY;
    private float dragX;
    private float dragY;

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View recycled, ViewGroup parent) {
            PhotoCell cell = recycled == null ? new PhotoCell(getContext()) : (PhotoCell) recycled;
            MediaItem item = items.get(position);
            PhotoCell.Mark mark = selected.isEmpty() ? PhotoCell.Mark.HIDDEN
                    : selected.contains(item.uri) ? PhotoCell.Mark.ON : PhotoCell.Mark.OFF;
            cell.bind(item, mark, thumbnails, columns <= SHARP_COLUMNS);
            return cell;
        }
    };

    private final Runnable autoScroll = new Runnable() {
        @Override public void run() {
            if (anchor < 0) return;
            int edge = getHeight() / 8;
            // Sweeping along the first or last row must not scroll; heading for the edge does.
            float travelled = dragY - downY;
            int step = dragY < edge && travelled < -touchSlop * 2 ? -edge / 4
                    : dragY > getHeight() - edge && travelled > touchSlop * 2 ? edge / 4 : 0;
            if (step != 0) {
                scrollListBy(step);
                extendDrag();
            }
            postOnAnimation(this);
        }
    };

    PhotoGrid(Context context, Thumbnails thumbnails, int columns, Listener listener) {
        super(context);
        this.thumbnails = thumbnails;
        this.listener = listener;
        this.columns = Math.max(MIN_COLUMNS, Math.min(MAX_COLUMNS, columns));
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        float density = getResources().getDisplayMetrics().density;
        setStretchMode(STRETCH_COLUMN_WIDTH);
        setHorizontalSpacing(Math.round(2 * density));
        setVerticalSpacing(Math.round(2 * density));
        setVerticalScrollBarEnabled(false); // The handle below shows the position.
        handleWidth = Math.round(5 * density);
        handleHeight = Math.round(52 * density);
        handleTouchWidth = Math.round(26 * density);
        setSelector(android.R.color.transparent);
        setAdapter(adapter);
        setOnItemClickListener((parent, view, position, id) -> {
            MediaItem item = items.get(position);
            if (selected.isEmpty()) {
                listener.onOpen(item);
                return;
            }
            if (!selected.remove(item.uri)) selected.add(item.uri);
            changed();
        });
        setOnItemLongClickListener((parent, view, position, id) -> {
            startSweep(position, true);
            return true;
        });
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        dragX = event.getX();
        dragY = event.getY();
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = dragX;
            downY = dragY;
            touchedHandle = isEnabled() && selected.isEmpty() && handleVisible
                    && downX >= getWidth() - handleTouchWidth
                    && downY >= handleTop() && downY <= handleTop() + handleHeight;
            handleGrab = downY - handleTop();
            undecided = isEnabled() && (touchedHandle || !selected.isEmpty());
            pinching = false;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            undecided = false;
            if (!pinching && isEnabled() && anchor < 0 && !draggingHandle && event.getPointerCount() == 2) {
                cancelListTouch(event);
                pinching = true;
                pinchSpan = span(event);
                pinchColumns = columns;
                pinchItem = pictureAt((event.getX(0) + event.getX(1)) / 2, (event.getY(0) + event.getY(1)) / 2);
                if (pinchItem == INVALID_POSITION) pinchItem = getFirstVisiblePosition();
            }
        } else if (action == MotionEvent.ACTION_MOVE && anchor < 0 && undecided) {
            float across = Math.abs(dragX - downX);
            float along = Math.abs(dragY - downY);
            if (Math.max(across, along) > touchSlop) {
                undecided = false;
                int start = pictureAt(downX, downY);
                if (touchedHandle) {
                    if (along > across) {
                        cancelListTouch(event);
                        draggingHandle = true;
                    }
                } else if (across > along && start != INVALID_POSITION) {
                    cancelListTouch(event);
                    startSweep(start, !selected.contains(items.get(start).uri));
                }
            }
        }
        if (pinching) { // Until every finger is up, so the last one cannot tap or scroll.
            if (action == MotionEvent.ACTION_MOVE && event.getPointerCount() == 2) pinch(event);
            else if (action == MotionEvent.ACTION_POINTER_UP) pinchSpan = 0;
            return true;
        }
        if (draggingHandle) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                draggingHandle = false;
                showHandle();
            } else {
                dragHandle();
            }
            return true;
        }
        if (anchor < 0) return super.onTouchEvent(event);
        if (action == MotionEvent.ACTION_MOVE) {
            extendDrag();
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            anchor = -1;
            event.setAction(MotionEvent.ACTION_CANCEL); // The list must not see this as a tap.
            super.onTouchEvent(event);
        }
        return true;
    }

    private static float span(MotionEvent event) {
        return (float) Math.hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1));
    }

    private void pinch(MotionEvent event) {
        if (pinchSpan <= 0) return;
        float wanted = pinchColumns * pinchSpan / Math.max(1, span(event));
        if (Math.abs(wanted - columns) < PINCH_STEP) return;
        int next = Math.max(MIN_COLUMNS, Math.min(MAX_COLUMNS, Math.round(wanted)));
        if (next == columns) return;
        columns = next;
        listener.onColumnsChanged(columns);
        adapter.notifyDataSetChanged();
        requestLayout();
        if (pinchItem < items.size()) keepInPlace(pinchItem, (event.getY(0) + event.getY(1)) / 2);
    }

    /** After the new layout, puts the picture between the fingers back under them. */
    private void keepInPlace(int position, float y) {
        setSelection(position);
        getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                getViewTreeObserver().removeOnPreDrawListener(this);
                View cell = getChildAt(position - getFirstVisiblePosition());
                if (cell != null) scrollListBy(Math.round(cell.getTop() + cell.getHeight() / 2f - y));
                return true;
            }
        });
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int shortSide = Math.min(getResources().getDisplayMetrics().widthPixels,
                getResources().getDisplayMetrics().heightPixels);
        setNumColumns(Math.max(columns, Math.round(columns * MeasureSpec.getSize(widthSpec) / (float) shortSide)));
        super.onMeasure(widthSpec, heightSpec);
    }

    /** The list drops the pending tap, long press or scroll of this touch. */
    private void cancelListTouch(MotionEvent event) {
        MotionEvent cancel = MotionEvent.obtain(event);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        super.onTouchEvent(cancel);
        cancel.recycle();
    }

    private void dragHandle() {
        int room = Math.max(1, getHeight() - handleHeight);
        handleDragTop = Math.max(0, Math.min(room, dragY - handleGrab));
        int last = items.size() - 1;
        setSelection(Math.round(handleDragTop / room * Math.max(0, items.size() - getChildCount())));
        if (handleDragTop >= room && last >= 0) setSelection(last);
        showHandle();
    }

    private float handleTop() {
        if (draggingHandle) return handleDragTop;
        int hidden = items.size() - getChildCount();
        if (hidden <= 0) return 0;
        float position = Math.min(1f, getFirstVisiblePosition() / (float) hidden);
        return position * (getHeight() - handleHeight);
    }

    private void showHandle() {
        handleVisible = true;
        removeCallbacks(hideHandle);
        if (!draggingHandle) postDelayed(hideHandle, HANDLE_VISIBLE_MS);
        invalidate();
    }

    @Override protected void onScrollChanged(int left, int top, int oldLeft, int oldTop) {
        super.onScrollChanged(left, top, oldLeft, oldTop);
        if (items == null || getChildCount() == 0) return; // Called while GridView is being constructed.
        int first = getFirstVisiblePosition();
        int offset = getChildAt(0).getTop();
        if (first == lastFirst && offset == lastTop) return;
        lastFirst = first;
        lastTop = offset;
        if (items.size() > getChildCount() * 3) showHandle();
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (!handleVisible) return;
        float right = getWidth() - handleWidth / 2f;
        float top = handleTop();
        float width = draggingHandle ? handleWidth * 2 : handleWidth;
        handlePaint.setColor(0x66000000); // Outline, so it shows on light and dark pictures alike.
        canvas.drawRoundRect(right - width - 2, top - 2, right + 2, top + handleHeight + 2, width, width, handlePaint);
        handlePaint.setColor(0xF2FFFFFF);
        canvas.drawRoundRect(right - width, top, right, top + handleHeight, width, width, handlePaint);
    }

    /** Like pointToPosition, but the thin gaps count as the picture next to them. */
    private int pictureAt(float x, float y) {
        int left = Math.round(x);
        int top = Math.round(y);
        int position = pointToPosition(left, top);
        int beside = getHorizontalSpacing() + 1;
        if (position == INVALID_POSITION) position = pointToPosition(left + beside, top);
        if (position == INVALID_POSITION) position = pointToPosition(left, top + beside);
        if (position == INVALID_POSITION) position = pointToPosition(left + beside, top + beside);
        return position;
    }

    private void startSweep(int position, boolean add) {
        beforeDrag = new LinkedHashSet<>(selected);
        adding = add;
        anchor = position;
        dragPosition = position;
        mark(position);
        changed();
        removeCallbacks(autoScroll);
        postOnAnimation(autoScroll);
    }

    private void mark(int position) {
        Uri uri = items.get(position).uri;
        if (adding) selected.add(uri);
        else selected.remove(uri);
    }

    private void extendDrag() {
        int position = pictureAt(dragX, dragY);
        if (position == INVALID_POSITION || position == dragPosition) return;
        dragPosition = position;
        selected.clear();
        selected.addAll(beforeDrag);
        for (int i = Math.min(anchor, position); i <= Math.max(anchor, position); i++) mark(i);
        changed();
    }

    void setItems(List<MediaItem> value) {
        anchor = -1;
        items.clear();
        items.addAll(value);
        Set<Uri> visible = new LinkedHashSet<>();
        for (MediaItem item : items) visible.add(item.uri);
        selected.retainAll(visible);
        changed();
    }

    List<MediaItem> selectedItems() {
        List<MediaItem> result = new ArrayList<>();
        for (MediaItem item : items) if (selected.contains(item.uri)) result.add(item);
        return result;
    }

    int selectedCount() { return selected.size(); }

    void toggleAll() {
        boolean all = selected.size() == items.size();
        selected.clear();
        if (!all) for (MediaItem item : items) selected.add(item.uri);
        changed();
    }

    void clearSelection() {
        selected.clear();
        changed();
    }

    private void changed() {
        adapter.notifyDataSetChanged();
        listener.onSelectionChanged();
    }
}
