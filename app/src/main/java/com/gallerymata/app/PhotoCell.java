package com.gallerymata.app;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

/** Square thumbnail with a selection badge and a video length. */
final class PhotoCell extends FrameLayout {
    enum Mark { HIDDEN, OFF, ON, UNSURE }

    final ImageView image;
    private final TextView badge;
    private final TextView duration;

    PhotoCell(Context context) {
        super(context);
        image = new ImageView(context);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setBackgroundColor(context.getColor(R.color.placeholder));
        addView(image, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        badge = new TextView(context);
        badge.setGravity(Gravity.CENTER);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(13);
        LayoutParams badgeParams = new LayoutParams(dp(24), dp(24), Gravity.TOP | Gravity.START);
        badgeParams.setMargins(dp(6), dp(6), 0, 0);
        addView(badge, badgeParams);

        duration = new TextView(context);
        duration.setTextColor(Color.WHITE);
        duration.setTextSize(11);
        duration.setShadowLayer(4, 0, 0, Color.BLACK);
        duration.setPadding(dp(6), dp(4), dp(6), dp(4));
        addView(duration, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END));
    }

    void bind(MediaItem item, Mark mark, Thumbnails thumbnails) { bind(item, mark, thumbnails, false); }

    void bind(MediaItem item, Mark mark, Thumbnails thumbnails, boolean sharp) {
        if (sharp) thumbnails.mediumInto(image, item);
        else thumbnails.into(image, item);
        long seconds = item.durationMs / 1000;
        duration.setText(item.video ? String.format(java.util.Locale.ROOT, "▶ %d:%02d", seconds / 60, seconds % 60) : "");
        badge.setVisibility(mark == Mark.HIDDEN ? GONE : VISIBLE);
        badge.setText(mark == Mark.ON ? "✓" : mark == Mark.UNSURE ? "?" : "");
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(mark == Mark.ON ? getContext().getColor(R.color.accent) : 0x66000000);
        circle.setStroke(dp(2), Color.WHITE);
        badge.setBackground(circle);
        float scale = mark == Mark.ON ? 0.88f : 1f;
        image.setScaleX(scale);
        image.setScaleY(scale);
        setContentDescription(item.name + (mark == Mark.ON ? ", 선택됨" : ""));
    }

    @Override protected void onMeasure(int width, int height) { super.onMeasure(width, width); }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
