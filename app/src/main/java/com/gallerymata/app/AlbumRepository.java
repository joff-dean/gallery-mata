package com.gallerymata.app;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class AlbumRepository {
    private final Context context;

    AlbumRepository(Context context) {
        this.context = context.getApplicationContext();
    }

    /** Every accessible folder, most recently touched first; items inside are newest first. */
    List<Album> scan() {
        Map<String, Album> albums = new LinkedHashMap<>();
        query(false, albums);
        query(true, albums);
        List<Album> result = new ArrayList<>(albums.values());
        for (Album album : result) album.items.sort(NEWEST_FIRST);
        result.sort((a, b) -> NEWEST_FIRST.compare(a.items.get(0), b.items.get(0)));
        return result;
    }

    static final Comparator<MediaItem> NEWEST_FIRST =
            Comparator.comparingLong((MediaItem item) -> item.takenMs).reversed();

    private void query(boolean videos, Map<String, Album> albums) {
        ContentResolver resolver = context.getContentResolver();
        Uri collection = videos
                ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                : MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL);
        String durationColumn = videos ? MediaStore.Video.VideoColumns.DURATION : null;
        List<String> projectionList = new ArrayList<>();
        Collections.addAll(projectionList,
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.WIDTH,
                MediaStore.MediaColumns.HEIGHT,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.DATE_TAKEN,
                MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME);
        if (durationColumn != null) projectionList.add(durationColumn);

        try (Cursor cursor = resolver.query(collection,
                projectionList.toArray(new String[0]), null, null,
                MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
            if (cursor == null) return;
            int idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID);
            int nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME);
            int pathCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH);
            int mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE);
            int widthCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.WIDTH);
            int heightCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.HEIGHT);
            int sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE);
            int modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED);
            int takenCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN);
            int albumCol = cursor.getColumnIndexOrThrow(MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME);
            int durationCol = durationColumn == null ? -1 : cursor.getColumnIndexOrThrow(durationColumn);

            while (cursor.moveToNext()) {
                long id = cursor.getLong(idCol);
                String path = MediaItem.normalizePath(cursor.getString(pathCol));
                String albumName = cursor.getString(albumCol);
                Album album = albums.computeIfAbsent(path, key -> new Album(key, albumName));
                album.items.add(new MediaItem(
                        ContentUris.withAppendedId(collection, id), id,
                        cursor.getString(nameCol), path, albumName,
                        cursor.getString(mimeCol), videos,
                        cursor.getInt(widthCol), cursor.getInt(heightCol),
                        durationCol < 0 ? 0 : cursor.getLong(durationCol),
                        cursor.getLong(sizeCol), cursor.getLong(modifiedCol),
                        cursor.getLong(takenCol)));
            }
        } catch (SecurityException ignored) {
            // The UI explains limited/denied access and lets the user request it again.
        }
    }

    private static final String[] INBOX_WORDS = {
            "camera", "카메라", "screenshot", "screenrecord", "화면캡처", "화면녹화", "스크린샷",
            "download", "다운로드", "kakaotalk", "카카오톡", "instagram", "facebook", "messenger",
            "twitter", "whatsapp", "telegram", "bluetooth", "quickshare", "nearbyshare"};

    /** Folders that apps dump mixed pictures into. They say nothing about what belongs in them. */
    static boolean looksLikeInbox(String path) {
        String value = MediaItem.displayNameForPath(path).toLowerCase(Locale.ROOT)
                .replaceAll("[ _-]", "");
        for (String word : INBOX_WORDS) if (value.startsWith(word)) return true;
        return value.equals("dcim") || value.equals("pictures") || value.equals("movies");
    }

    /** Android only lets apps move images under DCIM/ or Pictures/, and videos also under Movies/. */
    static boolean canReceive(String path, boolean onlyVideos) {
        return path.startsWith("DCIM/") || path.startsWith("Pictures/")
                || (onlyVideos && path.startsWith("Movies/"));
    }
}
