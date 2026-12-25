package com.gallerymata.app;

import android.content.Context;
import android.util.Log;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Runs the classifier over real files. All calls must come from the same worker thread. */
final class ClassifierEngine {
    interface Progress {
        void update(int done, int total);
    }

    static final class Suggestion {
        final MediaItem item;
        Album target;
        AlbumClassifier.Level level;
        boolean selected;
        /** Up to three folders to offer when the app is not sure. */
        final List<Album> candidates;

        Suggestion(MediaItem item, Album target, AlbumClassifier.Level level, List<Album> candidates) {
            this.candidates = candidates;
            this.item = item;
            this.target = target;
            this.level = level;
            this.selected = level == AlbumClassifier.Level.HIGH;
        }
    }

    static final int MIN_EXAMPLES = 3;
    private static final int MAX_EXAMPLES = 24;
    private static final int MAX_FILED = 12;

    private final Context context;
    private final FeatureStore store;
    private FeatureExtractor extractor;

    ClassifierEngine(Context context, FeatureStore store) {
        this.context = context;
        this.store = store;
    }

    /** Fills the cache ahead of time so that sorting starts quickly when the user asks for it. */
    void prepare(List<Album> targets, BooleanSupplier cancelled) {
        for (Album album : targets) {
            for (MediaItem item : examples(album, new LinkedHashSet<>())) {
                if (cancelled.getAsBoolean()) return;
                feature(item);
            }
        }
    }

    /** Returns null when cancelled. */
    List<Suggestion> analyze(List<Album> targets, Set<String> pinned, List<MediaItem> items,
                             BooleanSupplier cancelled, Progress progress) {
        Set<String> moving = new LinkedHashSet<>();
        for (MediaItem item : items) moving.add(item.uri.toString());
        List<List<MediaItem>> samples = new ArrayList<>();
        int total = items.size();
        for (Album album : targets) {
            List<MediaItem> sample = examples(album, moving);
            samples.add(sample);
            total += sample.size();
        }

        int done = 0;
        List<Album> usable = new ArrayList<>();
        List<List<FeatureRecord>> training = new ArrayList<>();
        for (int a = 0; a < targets.size(); a++) {
            List<FeatureRecord> features = new ArrayList<>();
            for (MediaItem item : samples.get(a)) {
                if (cancelled.getAsBoolean()) return null;
                FeatureRecord feature = feature(item);
                if (feature != null) features.add(feature);
                progress.update(++done, total);
            }
            if (features.size() >= MIN_EXAMPLES) {
                usable.add(targets.get(a));
                training.add(features);
            }
        }
        dropMixed(usable, training, pinned);
        AlbumClassifier classifier = training.isEmpty() ? null : new AlbumClassifier(training);

        List<Suggestion> result = new ArrayList<>();
        for (MediaItem item : items) {
            if (cancelled.getAsBoolean()) return null;
            FeatureRecord feature = classifier == null ? null : feature(item);
            AlbumClassifier.Match match = feature == null ? null : classifier.classify(feature);
            boolean matched = match != null && match.level != AlbumClassifier.Level.NONE;
            List<Album> candidates = new ArrayList<>();
            if (match != null) {
                for (int album : match.closest) {
                    boolean alreadyThere = usable.get(album).relativePath.equals(item.relativePath);
                    if (!alreadyThere && candidates.size() < 3) candidates.add(usable.get(album));
                }
            }
            result.add(new Suggestion(item, matched ? usable.get(match.album) : null,
                    matched ? match.level : AlbumClassifier.Level.NONE, candidates));
            progress.update(++done, total);
        }
        return result;
    }

    /** Removes folders of unrelated pictures, unless the user asked for them. Returns the removed ones. */
    static List<Album> dropMixed(List<Album> albums, List<List<FeatureRecord>> training, Set<String> pinned) {
        List<Album> dropped = new ArrayList<>();
        if (albums.size() < 3) return dropped;
        AlbumClassifier classifier = new AlbumClassifier(training);
        for (int a = albums.size() - 1; a >= 0 && albums.size() > 2; a--) {
            if (!classifier.isMixed(a) || pinned.contains(albums.get(a).relativePath)) continue;
            dropped.add(albums.remove(a));
            training.remove(a);
        }
        return dropped;
    }

    /** Sorts the user's own folders again and describes the result. Null when cancelled. */
    String measure(List<Album> targets, Set<String> pinned, BooleanSupplier cancelled, Progress progress) {
        List<Album> usable = new ArrayList<>();
        List<List<FeatureRecord>> training = new ArrayList<>();
        List<MediaItem> photos = new ArrayList<>();
        List<MediaItem> captures = new ArrayList<>();
        int done = 0;
        for (Album album : targets) {
            List<MediaItem> sample = examples(album, new LinkedHashSet<>());
            sample.sort(AlbumRepository.NEWEST_FIRST);
            List<FeatureRecord> features = new ArrayList<>();
            for (MediaItem item : sample) {
                if (cancelled.getAsBoolean()) return null;
                FeatureRecord feature = feature(item);
                if (feature == null) continue;
                features.add(feature);
                if (!item.video) (FeatureExtractor.looksLikeScreenshot(item) ? captures : photos).add(item);
            }
            progress.update(++done, targets.size() * 2);
            if (features.size() >= MIN_EXAMPLES) {
                usable.add(album);
                training.add(features);
            }
        }
        if (training.size() < 2) return "사진이 3장 이상 든 폴더가 2개 이상 있어야 잴 수 있습니다.";
        AccuracyReport everything = AccuracyReport.run(training, cancelled, (step, steps) -> { });
        if (everything == null) return null;
        List<Album> dropped = dropMixed(usable, training, pinned);
        List<String> names = new ArrayList<>();
        for (Album album : usable) names.add(album.name);
        AccuracyReport report = AccuracyReport.run(training, cancelled,
                (step, steps) -> progress.update(steps + step, steps * 2));
        if (report == null) return null;
        long start = System.nanoTime();
        new AlbumClassifier(training);
        long prepare = (System.nanoTime() - start) / 1_000_000;
        StringBuilder left = new StringBuilder();
        if (!dropped.isEmpty()) {
            left.append("\n뒤섞여 있어 기준에서 뺀 폴더 (빼지 않으면 1순위 정답 ")
                    .append(everything.firstChoiceCorrect()).append('/').append(everything.pictures()).append(")\n");
            for (Album album : dropped) left.append("· ").append(album.name).append('\n');
        }
        return report.describe(names) + left + "\n속도\n· 사진 1장 " + medianMillis(photos)
                + "\n· 스크린샷 1장 " + medianMillis(captures)
                + "\n· 폴더 비교 준비 " + prepare + "ms\n";
    }

    /** Analyses a few files again without the cache. */
    private String medianMillis(List<MediaItem> items) {
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < Math.min(15, items.size()); i++) {
            long start = System.nanoTime();
            try {
                if (extractor == null) extractor = new FeatureExtractor(context);
                extractor.extract(items.get(i * items.size() / Math.min(15, items.size())));
                times.add((System.nanoTime() - start) / 1_000_000);
            } catch (Exception ignored) {
                // Unreadable files are left out of the timing.
            }
        }
        times.sort(null);
        return times.isEmpty() ? "해당 없음" : times.get(times.size() / 2) + "ms";
    }

    /** Null when the file cannot be decoded; one broken file must not stop the rest. */
    FeatureRecord feature(MediaItem item) {
        String key = item.uri.toString();
        FeatureRecord cached = store.get(key, item.modifiedSeconds);
        List<float[]> faces = store.faces(key, item.modifiedSeconds);
        if (cached != null && faces != null) return new FeatureRecord(cached.vector, cached.tokens, faces);
        try {
            if (extractor == null) extractor = new FeatureExtractor(context);
            if (cached != null) {
                faces = extractor.faces(item);
                store.putFaces(key, item.modifiedSeconds, faces);
                return new FeatureRecord(cached.vector, cached.tokens, faces);
            }
            FeatureRecord fresh = extractor.extract(item);
            store.put(key, item.modifiedSeconds, fresh);
            store.putFaces(key, item.modifiedSeconds, fresh.faces);
            return fresh;
        } catch (Exception error) {
            Log.w("GalleryMata", "Cannot analyse " + item.uri, error);
            return null;
        }
    }

    /**
     * What the user filed here through the app, then the newest pictures, then a spread over the
     * rest. The spread is ordered by a hash of the id so it stays the same (and cached) as albums grow.
     */
    List<MediaItem> examples(Album album, Set<String> exclude) {
        Set<String> filed = store.filedInto(album.relativePath);
        List<MediaItem> pool = new ArrayList<>();
        List<MediaItem> result = new ArrayList<>();
        for (MediaItem item : album.items) {
            String key = item.uri.toString();
            if (exclude.contains(key)) continue;
            if (filed.contains(key) && result.size() < MAX_FILED) result.add(item);
            else pool.add(item);
        }
        int newest = Math.min(pool.size(), Math.min(6, MAX_EXAMPLES - result.size()));
        result.addAll(pool.subList(0, newest));
        List<MediaItem> rest = new ArrayList<>(pool.subList(newest, pool.size()));
        rest.sort(Comparator.comparingLong(item -> item.id * 0x9E3779B97F4A7C15L));
        result.addAll(rest.subList(0, Math.min(rest.size(), MAX_EXAMPLES - result.size())));
        return result;
    }

    void close() {
        if (extractor != null) extractor.close();
        extractor = null;
    }
}
