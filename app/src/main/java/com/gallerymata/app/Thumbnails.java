package com.gallerymata.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.util.Size;
import android.widget.ImageView;

import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Loads grid thumbnails. Newest requests first, and cells that scrolled away are skipped. */
final class Thumbnails {
    private static final Size SIZE = new Size(256, 256);
    private static final Size MEDIUM = new Size(512, 512);
    private static final Size LARGE = new Size(1024, 1024);
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> cache =
            new LruCache<>((int) (Runtime.getRuntime().maxMemory() / 6)) {
                @Override protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
            };
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 1, TimeUnit.SECONDS,
            new LinkedBlockingDeque<>() {
                @Override public boolean offer(Runnable task) { return offerFirst(task); }
            });

    Thumbnails(Context context) { this.context = context.getApplicationContext(); }

    void into(ImageView view, MediaItem item) { load(view, item, SIZE); }

    /** For grids with only two or three pictures in a row. */
    void mediumInto(ImageView view, MediaItem item) { load(view, item, MEDIUM); }

    /** Sharp enough to fill the width of the screen. */
    void largeInto(ImageView view, MediaItem item) { load(view, item, LARGE); }

    private void load(ImageView view, MediaItem item, Size size) {
        String key = key(item, size);
        if (key.equals(view.getTag())) return;
        view.setTag(key);
        Bitmap cached = cache.get(key);
        // Until the sharper one is ready, show the small one if it is at hand.
        view.setImageBitmap(cached != null ? cached : cache.get(key(item, SIZE)));
        if (cached != null) return;
        pool.execute(() -> {
            if (!key.equals(view.getTag())) return;
            try {
                Bitmap bitmap = context.getContentResolver().loadThumbnail(item.uri, size, null);
                cache.put(key, bitmap);
                main.post(() -> { if (key.equals(view.getTag())) view.setImageBitmap(bitmap); });
            } catch (Exception ignored) {
                // Unreadable file: the neutral placeholder stays.
            }
        });
    }

    private static String key(MediaItem item, Size size) {
        return item.uri + "@" + item.modifiedSeconds + "@" + size;
    }

    void close() { pool.shutdownNow(); }
}
