package com.gallerymata.app;

import android.content.Context;
import android.net.Uri;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.GridView;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Gallery grid. Long-press starts selecting; keep dragging to sweep over more pictures. */
final class PhotoGrid extends GridView {
    interface Listener {
        void onSelectionChanged();
        void onOpen(MediaItem item);
    }

    private final Thumbnails thumbnails;
    private final Listener listener;
    private final List<MediaItem> items = new ArrayList<>();
    private final Set<Uri> selected = new LinkedHashSet<>();
    private Set<Uri> beforeDrag;
    private int anchor = -1;
    private int dragPosition = -1;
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
            cell.bind(item, mark, thumbnails);
            return cell;
        }
    };

    private final Runnable autoScroll = new Runnable() {
        @Override public void run() {
            if (anchor < 0) return;
            int edge = getHeight() / 8;
            int step = dragY < edge ? -edge / 4 : dragY > getHeight() - edge ? edge / 4 : 0;
            if (step != 0) {
                scrollListBy(step);
                extendDrag();
            }
            postOnAnimation(this);
        }
    };

    PhotoGrid(Context context, Thumbnails thumbnails, Listener listener) {
        super(context);
        this.thumbnails = thumbnails;
        this.listener = listener;
        float density = getResources().getDisplayMetrics().density;
        setNumColumns(AUTO_FIT);
        setColumnWidth(Math.round(88 * density));
        setStretchMode(STRETCH_COLUMN_WIDTH);
        setHorizontalSpacing(Math.round(2 * density));
        setVerticalSpacing(Math.round(2 * density));
        setFastScrollEnabled(true);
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
            beforeDrag = new LinkedHashSet<>(selected);
            anchor = position;
            dragPosition = position;
            selected.add(items.get(position).uri);
            changed();
            postOnAnimation(autoScroll);
            return true;
        });
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        dragX = event.getX();
        dragY = event.getY();
        if (anchor < 0) return super.onTouchEvent(event);
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_MOVE) {
            extendDrag();
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            anchor = -1;
            event.setAction(MotionEvent.ACTION_CANCEL); // The list must not see this as a tap.
            super.onTouchEvent(event);
        }
        return true;
    }

    private void extendDrag() {
        int position = pointToPosition(Math.round(dragX), Math.round(dragY));
        if (position == INVALID_POSITION || position == dragPosition) return;
        dragPosition = position;
        selected.clear();
        selected.addAll(beforeDrag);
        for (int i = Math.min(anchor, position); i <= Math.max(anchor, position); i++) selected.add(items.get(i).uri);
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
