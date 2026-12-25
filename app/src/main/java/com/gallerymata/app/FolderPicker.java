package com.gallerymata.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Searchable folder list. A null entry stands for "all photos".
 * The folder the files are already in is listed, but marked and not selectable.
 */
final class FolderPicker {
    private FolderPicker() { }

    static void show(Activity activity, String title, List<Album> albums, String currentPath,
                     Thumbnails thumbnails, Runnable onCreate, Consumer<Album> onPick) {
        float density = activity.getResources().getDisplayMetrics().density;
        int pad = Math.round(16 * density);
        List<Album> visible = new ArrayList<>(albums);

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        EditText search = new EditText(activity);
        search.setHint("폴더 이름 검색");
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchParams.setMargins(pad, 0, pad, 0);
        content.addView(search, searchParams);
        ListView list = new ListView(activity);
        list.setDivider(null);
        content.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return visible.size(); }
            @Override public Object getItem(int position) { return visible.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                LinearLayout row = (LinearLayout) recycled;
                if (row == null) {
                    row = new LinearLayout(activity);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(pad, pad / 3, pad, pad / 3);
                    ImageView cover = new ImageView(activity);
                    cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    cover.setBackgroundColor(activity.getColor(R.color.placeholder));
                    int side = Math.round(52 * density);
                    row.addView(cover, new LinearLayout.LayoutParams(side, side));
                    TextView label = new TextView(activity);
                    label.setTextSize(16);
                    label.setTextColor(activity.getColor(R.color.text_primary));
                    label.setPadding(pad, 0, 0, 0);
                    row.addView(label);
                }
                Album album = visible.get(position);
                ImageView cover = (ImageView) row.getChildAt(0);
                if (album == null) {
                    cover.setTag(null);
                    cover.setImageBitmap(null);
                } else {
                    thumbnails.into(cover, album.items.get(0));
                }
                ((TextView) row.getChildAt(1)).setText(album == null ? "전체 사진"
                        : album.name + "  " + album.items.size() + (isCurrent(album, currentPath) ? "  · 현재 폴더" : ""));
                row.setAlpha(isCurrent(album, currentPath) ? 0.5f : 1f);
                return row;
            }
        };
        list.setAdapter(adapter);

        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(title).setView(content).setNegativeButton("닫기", null);
        if (onCreate != null) builder.setNeutralButton("+ 새 폴더", (dialog, which) -> onCreate.run());
        AlertDialog dialog = builder.create();
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (isCurrent(visible.get(position), currentPath)) {
                Toast.makeText(activity, "이미 이 폴더에 있습니다.", Toast.LENGTH_SHORT).show();
                return;
            }
            dialog.dismiss();
            onPick.accept(visible.get(position));
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable text) {
                String query = text.toString().trim().toLowerCase(Locale.ROOT);
                visible.clear();
                for (Album album : albums) {
                    if (query.isEmpty() || (album != null && album.name.toLowerCase(Locale.ROOT).contains(query))) {
                        visible.add(album);
                    }
                }
                adapter.notifyDataSetChanged();
            }
        });
        dialog.show();
    }

    private static boolean isCurrent(Album album, String path) {
        return album != null && album.relativePath.equals(path);
    }
}
