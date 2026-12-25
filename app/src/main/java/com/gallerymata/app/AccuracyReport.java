package com.gallerymata.app;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Checks sorting against folders the user already made: hides part of each folder, sorts it again
 * and counts how often it comes back. Reads only.
 */
final class AccuracyReport {
    private static final int FOLDS = 5;

    /** Indexed by AlbumClassifier.Level. */
    final int[] total = new int[3];
    final int[] correct = new int[3];
    /** Pictures judged while their own folder was missing altogether. */
    final int[] homeless = new int[3];
    /** confusion[a][b]: pictures of folder a whose best match was b. */
    final int[][] confusion;

    private AccuracyReport(int albums) { confusion = new int[albums][albums]; }

    int pictures() { return total[0] + total[1] + total[2]; }
    int firstChoiceCorrect() { return correct[0] + correct[1] + correct[2]; }

    /**
     * Each album holds at least three examples in time order. Neighbours in time are hidden
     * together, so burst shots cannot vouch for each other. Returns null when cancelled.
     */
    static AccuracyReport run(List<List<FeatureRecord>> albums, BooleanSupplier cancelled,
                              ClassifierEngine.Progress progress) {
        int count = albums.size();
        AccuracyReport report = new AccuracyReport(count);
        for (int fold = 0; fold < FOLDS; fold++) {
            if (cancelled.getAsBoolean()) return null;
            List<List<FeatureRecord>> training = new ArrayList<>();
            for (List<FeatureRecord> album : albums) {
                List<FeatureRecord> kept = new ArrayList<>();
                for (int e = 0; e < album.size(); e++) if (fold(e, album.size()) != fold) kept.add(album.get(e));
                training.add(kept);
            }
            AlbumClassifier classifier = new AlbumClassifier(training);
            for (int a = 0; a < count; a++) {
                List<FeatureRecord> album = albums.get(a);
                for (int e = 0; e < album.size(); e++) {
                    if (fold(e, album.size()) != fold) continue;
                    AlbumClassifier.Match match = classifier.classify(album.get(e));
                    report.total[match.level.ordinal()]++;
                    if (match.album == a) report.correct[match.level.ordinal()]++;
                    report.confusion[a][match.album]++;
                }
            }
            progress.update(fold + 1, FOLDS * 2);
        }
        for (int fold = 0; fold < FOLDS; fold++) {
            if (cancelled.getAsBoolean()) return null;
            List<List<FeatureRecord>> others = new ArrayList<>();
            for (int a = 0; a < count; a++) if (a % FOLDS != fold) others.add(albums.get(a));
            if (others.size() >= 2 && others.size() < count) {
                AlbumClassifier classifier = new AlbumClassifier(others);
                for (int a = fold; a < count; a += FOLDS) {
                    for (FeatureRecord record : albums.get(a)) {
                        report.homeless[classifier.classify(record).level.ordinal()]++;
                    }
                }
            }
            progress.update(FOLDS + fold + 1, FOLDS * 2);
        }
        return report;
    }

    private static int fold(int index, int size) { return index * FOLDS / size; }

    String describe(List<String> names) {
        StringBuilder text = new StringBuilder();
        text.append("폴더 ").append(names.size()).append("개, 사진 ").append(pictures()).append("장\n\n");
        text.append("1순위 폴더가 정답: ").append(ratio(firstChoiceCorrect(), pictures())).append('\n');
        text.append("미리 체크된 것 중 정답: ").append(ratio(correct[0], total[0])).append('\n');
        text.append("? 표시된 것 중 정답: ").append(ratio(correct[1], total[1])).append('\n');
        text.append("폴더 없음으로 남김: ").append(total[2]).append("장\n");
        int strays = homeless[0] + homeless[1] + homeless[2];
        if (strays > 0) text.append("맞는 폴더가 없는데 체크됨: ").append(ratio(homeless[0], strays)).append('\n');
        text.append("\n폴더별 1순위 정답 (낮은 순)\n");
        List<Integer> order = new ArrayList<>();
        for (int a = 0; a < names.size(); a++) order.add(a);
        order.sort((x, y) -> Double.compare(rate(x), rate(y)));
        for (int a : order) {
            int size = size(a);
            text.append("· ").append(names.get(a)).append(' ').append(confusion[a][a]).append('/').append(size);
            int rival = -1;
            for (int b = 0; b < names.size(); b++) {
                if (b != a && confusion[a][b] > 0 && (rival < 0 || confusion[a][b] > confusion[a][rival])) rival = b;
            }
            if (rival >= 0) text.append("  → ").append(names.get(rival)).append(' ').append(confusion[a][rival]);
            text.append('\n');
        }
        return text.toString();
    }

    private int size(int album) {
        int size = 0;
        for (int value : confusion[album]) size += value;
        return size;
    }

    private double rate(int album) { return confusion[album][album] / (double) size(album); }

    private static String ratio(int part, int whole) {
        return part + "/" + whole + (whole == 0 ? "" : " (" + Math.round(100f * part / whole) + "%)");
    }
}
