package com.gallerymata.app;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Sorting proposal grouped by destination folder. Tap includes or excludes, long-press re-targets. */
final class ReviewAdapter extends BaseAdapter {
    interface Listener {
        void onChanged();
        void onRetarget(List<ClassifierEngine.Suggestion> suggestions);
        void onUnsure(ClassifierEngine.Suggestion suggestion);
    }

    private static final int COLUMNS = 4;

    private static final class Row {
        Album header;
        boolean isHeader;
        List<ClassifierEngine.Suggestion> items;
    }

    private final Context context;
    private final Thumbnails thumbnails;
    private final Listener listener;
    private final List<ClassifierEngine.Suggestion> suggestions;
    private final List<Row> rows = new ArrayList<>();

    ReviewAdapter(Context context, Thumbnails thumbnails,
                  List<ClassifierEngine.Suggestion> suggestions, Listener listener) {
        this.context = context;
        this.thumbnails = thumbnails;
        this.suggestions = suggestions;
        this.listener = listener;
        rebuild();
    }

    void rebuild() {
        Map<Album, List<ClassifierEngine.Suggestion>> groups = new LinkedHashMap<>();
        List<ClassifierEngine.Suggestion> unmatched = new ArrayList<>();
        // Confident ones lead each group, so doubtful ones are found together at its end.
        for (AlbumClassifier.Level level : AlbumClassifier.Level.values()) {
            for (ClassifierEngine.Suggestion suggestion : suggestions) {
                if (suggestion.level != level) continue;
                if (suggestion.target == null) unmatched.add(suggestion);
                else groups.computeIfAbsent(suggestion.target, key -> new ArrayList<>()).add(suggestion);
            }
        }
        rows.clear();
        groups.forEach(this::addGroup);
        if (!unmatched.isEmpty()) addGroup(null, unmatched);
        notifyDataSetChanged();
        listener.onChanged();
    }

    private void addGroup(Album album, List<ClassifierEngine.Suggestion> group) {
        Row header = new Row();
        header.isHeader = true;
        header.header = album;
        header.items = group;
        rows.add(header);
        for (int i = 0; i < group.size(); i += COLUMNS) {
            Row row = new Row();
            row.items = group.subList(i, Math.min(group.size(), i + COLUMNS));
            rows.add(row);
        }
    }

    private static boolean isUnsure(ClassifierEngine.Suggestion suggestion) {
        return !suggestion.selected && suggestion.level != AlbumClassifier.Level.HIGH;
    }

    /** Undecided pictures in the order shown on screen. */
    List<ClassifierEngine.Suggestion> unsure() {
        List<ClassifierEngine.Suggestion> result = new ArrayList<>();
        for (Row row : rows) {
            if (!row.isHeader) for (ClassifierEngine.Suggestion s : row.items) if (isUnsure(s)) result.add(s);
        }
        return result;
    }

    List<ClassifierEngine.Suggestion> selected() {
        List<ClassifierEngine.Suggestion> result = new ArrayList<>();
        for (ClassifierEngine.Suggestion s : suggestions) if (s.selected && s.target != null) result.add(s);
        return result;
    }

    @Override public int getCount() { return rows.size(); }
    @Override public Object getItem(int position) { return rows.get(position); }
    @Override public long getItemId(int position) { return position; }
    @Override public int getViewTypeCount() { return 2; }
    @Override public int getItemViewType(int position) { return rows.get(position).isHeader ? 0 : 1; }
    @Override public boolean areAllItemsEnabled() { return false; }
    @Override public boolean isEnabled(int position) { return false; }

    @Override public View getView(int position, View recycled, ViewGroup parent) {
        Row row = rows.get(position);
        return row.isHeader ? header(row, (LinearLayout) recycled) : photos(row, (LinearLayout) recycled);
    }

    private View header(Row row, LinearLayout view) {
        if (view == null) {
            view = new LinearLayout(context);
            view.setGravity(Gravity.CENTER_VERTICAL);
            view.setPadding(dp(16), dp(14), dp(8), dp(4));
            TextView title = new TextView(context);
            title.setTextSize(16);
            title.setTextColor(context.getColor(R.color.text_primary));
            view.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView change = new TextView(context);
            change.setTextSize(14);
            change.setTextColor(context.getColor(R.color.primary));
            change.setGravity(Gravity.CENTER);
            change.setPadding(dp(12), 0, dp(12), 0);
            view.addView(change, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        }
        int checked = 0;
        for (ClassifierEngine.Suggestion s : row.items) if (s.selected) checked++;
        ((TextView) view.getChildAt(0)).setText(row.header == null
                ? "비슷한 폴더 없음 · " + row.items.size() + "개는 그대로 둡니다"
                : row.header.name + " · " + checked + "/" + row.items.size());
        TextView change = (TextView) view.getChildAt(1);
        change.setText(row.header == null ? "폴더 지정" : "폴더 변경");
        change.setOnClickListener(v -> listener.onRetarget(new ArrayList<>(row.items)));
        return view;
    }

    private View photos(Row row, LinearLayout view) {
        if (view == null) {
            view = new LinearLayout(context);
            for (int i = 0; i < COLUMNS; i++) {
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                params.setMargins(dp(1), dp(1), dp(1), dp(1));
                view.addView(new PhotoCell(context), params);
            }
        }
        for (int i = 0; i < COLUMNS; i++) {
            PhotoCell cell = (PhotoCell) view.getChildAt(i);
            if (i >= row.items.size()) {
                cell.setVisibility(View.INVISIBLE);
                continue;
            }
            cell.setVisibility(View.VISIBLE);
            ClassifierEngine.Suggestion suggestion = row.items.get(i);
            cell.bind(suggestion.item, suggestion.selected ? PhotoCell.Mark.ON
                    : suggestion.level == AlbumClassifier.Level.REVIEW ? PhotoCell.Mark.UNSURE
                    : PhotoCell.Mark.OFF, thumbnails);
            cell.setOnClickListener(v -> {
                if (isUnsure(suggestion)) {
                    listener.onUnsure(suggestion);
                    return;
                }
                suggestion.selected = !suggestion.selected;
                notifyDataSetChanged();
                listener.onChanged();
            });
            cell.setOnLongClickListener(v -> {
                listener.onRetarget(List.of(suggestion));
                return true;
            });
        }
        return view;
    }

    private int dp(int value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }
}
