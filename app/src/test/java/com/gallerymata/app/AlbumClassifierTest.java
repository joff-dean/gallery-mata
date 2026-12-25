package com.gallerymata.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

public class AlbumClassifierTest {
    private static final int SIZE = 64;
    private final Random random = new Random(7);

    /** A shared offset mimics real embeddings, which all point roughly the same way. */
    private FeatureRecord near(int axis, String... tokens) {
        float[] vector = new float[SIZE];
        for (int i = 0; i < SIZE; i++) vector[i] = 1f + (float) random.nextGaussian() * 0.15f;
        if (axis >= 0) vector[axis] += 2.5f;
        AlbumClassifier.normalize(vector);
        return new FeatureRecord(vector, Set.of(tokens));
    }

    private List<FeatureRecord> album(int size, int axis, String... tokens) {
        List<FeatureRecord> result = new ArrayList<>();
        for (int i = 0; i < size; i++) result.add(near(axis, tokens));
        return result;
    }

    @Test public void matchesTheAlbumWithSimilarContent() {
        AlbumClassifier classifier = new AlbumClassifier(List.of(album(10, 0), album(10, 1), album(3, 2)));
        for (int axis = 0; axis < 3; axis++) {
            int confident = 0;
            for (int i = 0; i < 20; i++) {
                AlbumClassifier.Match match = classifier.classify(near(axis));
                assertEquals(axis, match.album);
                if (match.level == AlbumClassifier.Level.HIGH) confident++;
            }
            assertNotEquals(0, confident);
        }
    }

    @Test public void leavesUnrelatedPicturesAlone() {
        AlbumClassifier classifier = new AlbumClassifier(List.of(album(10, 0), album(10, 1), album(10, 2)));
        for (int i = 0; i < 20; i++) {
            assertEquals(AlbumClassifier.Level.NONE, classifier.classify(near(40)).level);
        }
    }

    @Test public void neverMovesAutomaticallyBetweenIndistinguishableAlbums() {
        AlbumClassifier classifier = new AlbumClassifier(List.of(album(12, 0), album(12, 0), album(12, 1)));
        int confident = 0;
        for (int i = 0; i < 30; i++) {
            if (classifier.classify(near(0)).level == AlbumClassifier.Level.HIGH) confident++;
        }
        assertEquals(0, confident);
    }

    @Test public void textSeparatesLookalikeScreenshots() {
        AlbumClassifier classifier = new AlbumClassifier(List.of(
                album(8, 0, "주문", "배송", "결제", "상품"), album(8, 0, "출발", "탑승", "항공", "좌석")));
        assertEquals(1, classifier.classify(near(0, "탑승", "항공", "좌석", "게이트")).album);
    }

    @Test public void worksWithASingleAlbum() {
        AlbumClassifier classifier = new AlbumClassifier(List.of(album(5, 0)));
        assertNotEquals(AlbumClassifier.Level.NONE, classifier.classify(near(0)).level);
    }

    @Test public void reportCountsEveryPictureOnce() {
        AccuracyReport report = AccuracyReport.run(
                List.of(album(3, 0), album(7, 1), album(24, 2)), () -> false, (done, total) -> { });
        assertEquals(34, report.pictures());
        assertEquals(34, report.firstChoiceCorrect());
        assertEquals(34, report.homeless[0] + report.homeless[1] + report.homeless[2]);
    }

    @Test public void reportExposesFoldersThatCannotBeToldApart() {
        AccuracyReport report = AccuracyReport.run(
                List.of(album(20, 0), album(20, 0), album(20, 1)), () -> false, (done, total) -> { });
        assertEquals(20, report.confusion[2][2]);
        assertNotEquals(0, report.confusion[0][1] + report.confusion[1][0]);
    }

    @Test public void recognisesAFolderOfUnrelatedPictures() {
        List<FeatureRecord> mixed = new ArrayList<>();
        for (int i = 0; i < 12; i++) mixed.add(near(i % 3));
        AlbumClassifier classifier = new AlbumClassifier(List.of(album(12, 0), album(12, 1), album(12, 2), mixed));
        assertEquals(true, classifier.isMixed(3));
        for (int a = 0; a < 3; a++) assertEquals(false, classifier.isMixed(a));
    }

    private FeatureRecord portrait(int scene, int person) {
        float[] face = new float[128];
        for (int i = 0; i < face.length; i++) face[i] = 0.5f + (float) random.nextGaussian() * 0.2f;
        face[person] += 6;
        AlbumClassifier.normalize(face);
        return new FeatureRecord(near(scene).vector, Set.of(), List.of(face));
    }

    @Test public void facesSeparatePeopleInTheSameScene() {
        List<List<FeatureRecord>> albums = new ArrayList<>();
        for (int person = 0; person < 3; person++) {
            List<FeatureRecord> album = new ArrayList<>();
            for (int i = 0; i < 8; i++) album.add(portrait(0, person));
            albums.add(album);
        }
        albums.add(album(8, 1));
        AlbumClassifier classifier = new AlbumClassifier(albums);
        for (int person = 0; person < 3; person++) assertEquals(person, classifier.classify(portrait(0, person)).album);
        assertEquals(3, classifier.classify(near(1)).album);
    }

    @Test public void alignmentUndoesRotationScaleAndShift() {
        float[] to = {38, 51, 73, 51, 56, 71, 41, 92, 70, 92};
        float[] from = new float[10];
        for (int i = 0; i < 10; i += 2) { // Rotate by 90 degrees, double, shift.
            from[i] = -2 * to[i + 1] + 300;
            from[i + 1] = 2 * to[i] + 40;
        }
        float[] m = FaceFinder.similarity(from, to);
        for (int i = 0; i < 10; i += 2) {
            assertEquals(to[i], m[0] * from[i] - m[1] * from[i + 1] + m[2], 0.01f);
            assertEquals(to[i + 1], m[1] * from[i] + m[0] * from[i + 1] + m[3], 0.01f);
        }
    }

    @Test public void offersTheClosestAlbumsBestFirst() {
        AlbumClassifier classifier = new AlbumClassifier(List.of(album(8, 0), album(8, 1), album(8, 2), album(8, 3), album(8, 4)));
        AlbumClassifier.Match match = classifier.classify(near(3));
        assertEquals(4, match.closest.length);
        assertEquals(3, match.closest[0]);
        assertEquals(match.album, match.closest[0]);
        assertEquals(1, new AlbumClassifier(List.of(album(4, 0))).classify(near(0)).closest.length);
    }
}
