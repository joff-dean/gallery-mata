package com.gallerymata.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * Matches a picture to the album whose existing pictures look most alike.
 *
 * Thresholds are not fixed numbers: each album's own pictures are held out one at a time to learn
 * how well its members normally match it, and how well outsiders do.
 */
final class AlbumClassifier {
    enum Level { HIGH, REVIEW, NONE }

    static final class Match {
        final int album;
        final float score;
        final Level level;
        /** The most similar albums, best first. */
        final int[] closest;

        Match(int album, float score, Level level, int[] closest) {
            this.closest = closest;
            this.album = album;
            this.score = score;
            this.level = level;
        }
    }

    private static final int NEIGHBOURS = 3;
    private static final int CLOSEST = 4;
    private static final int FACE_NEIGHBOURS = 2;
    private static final int MIN_TOKENS = 3;
    private static final float HIGH_MARGIN = 0.06f;
    private static final float MIN_PRECISION = 0.6f;
    private static final float MIN_COHERENCE = 0.3f;
    private static final int ENOUGH_TO_JUDGE = 6;

    private final float[][][] vectors;
    private final float[][][][] faces;
    private final float[] faceMean;
    private final FeatureRecord[][] records;
    private final float[][] sums;
    private final float[] mean;
    private final Map<String, Float> tokenWeight = new HashMap<>();
    private final float[] highThreshold;
    private final float[] reviewThreshold;
    private final float[] precision;
    private final float[] coherence;

    /** Every album needs at least two examples. */
    AlbumClassifier(List<List<FeatureRecord>> albums) {
        this(albums, albums.size() >= 3);
        calibrate(albums);
    }

    private AlbumClassifier(List<List<FeatureRecord>> albums, boolean removeCommonPart) {
        int count = albums.size();
        int size = albums.get(0).get(0).vector.length;
        vectors = new float[count][][];
        records = new FeatureRecord[count][];
        sums = new float[count][size];
        mean = new float[size];

        // Raw embeddings all share a large common component. Removing it is what makes
        // the remaining similarity say something about content. It takes a few albums to estimate.
        if (removeCommonPart) {
            for (List<FeatureRecord> album : albums) {
                for (FeatureRecord record : album) {
                    for (int i = 0; i < size; i++) mean[i] += record.vector[i] / album.size() / count;
                }
            }
        }
        int documents = 0;
        for (int a = 0; a < count; a++) {
            List<FeatureRecord> album = albums.get(a);
            records[a] = album.toArray(new FeatureRecord[0]);
            vectors[a] = new float[album.size()][];
            for (int e = 0; e < album.size(); e++) {
                vectors[a][e] = center(album.get(e).vector);
                for (int i = 0; i < size; i++) sums[a][i] += vectors[a][e][i];
                for (String token : album.get(e).tokens) tokenWeight.merge(token, 1f, Float::sum);
                documents++;
            }
        }
        float all = 1 + documents;
        tokenWeight.replaceAll((token, seen) -> (float) Math.log(all / seen));

        // Face vectors share a common component too; without it, strangers look less alike.
        faces = new float[count][][][];
        float[] common = new float[0];
        int withFaces = 0;
        for (FeatureRecord[] album : records) {
            for (FeatureRecord record : album) {
                for (float[] face : record.faces) {
                    if (common.length == 0) common = new float[face.length];
                    for (int i = 0; i < common.length; i++) common[i] += face[i];
                    withFaces++;
                }
            }
        }
        for (int i = 0; i < common.length; i++) common[i] /= Math.max(1, withFaces);
        faceMean = common;
        for (int a = 0; a < count; a++) {
            faces[a] = new float[records[a].length][][];
            for (int e = 0; e < faces[a].length; e++) faces[a][e] = centerFaces(records[a][e]);
        }
        highThreshold = new float[count];
        reviewThreshold = new float[count];
        precision = new float[count];
        coherence = new float[count];
    }

    private void calibrate(List<List<FeatureRecord>> albums) {
        int count = albums.size();
        float[][] own = new float[count][];
        int[][] winners = new int[count][];
        float[][] strays = new float[count][];
        // Every album is independent, and large libraries need all cores to stay responsive.
        IntStream.range(0, count).parallel().forEach(a -> {
            own[a] = new float[vectors[a].length];
            winners[a] = new int[own[a].length];
            for (int e = 0; e < own[a].length; e++) {
                int best = a;
                float bestScore = own[a][e] = score(vectors[a][e], faces[a][e], records[a][e], a, e);
                for (int b = 0; b < count; b++) {
                    if (b == a) continue;
                    float score = score(vectors[a][e], faces[a][e], records[a][e], b, -1);
                    if (score > bestScore) { bestScore = score; best = b; }
                }
                winners[a][e] = best;
            }
            Arrays.sort(own[a]);
            strays[a] = new float[count == 1 ? 0 : own[a].length];
            if (count == 1) return;
            // Pretend this album does not exist: its pictures now show how high
            // something without a fitting album can score.
            List<List<FeatureRecord>> others = new ArrayList<>(albums);
            others.remove(a);
            AlbumClassifier without = new AlbumClassifier(others, count >= 3);
            for (int e = 0; e < strays[a].length; e++) {
                FeatureRecord record = records[a][e];
                float[] vector = without.center(record.vector);
                float[][] recordFaces = without.centerFaces(record);
                float highest = Float.NEGATIVE_INFINITY;
                for (int b = 0; b < others.size(); b++) {
                    highest = Math.max(highest, without.score(vector, recordFaces, record, b, -1));
                }
                strays[a][e] = highest;
            }
        });
        int[] won = new int[count];
        int[] wonCorrectly = new int[count];
        int strayCount = 0;
        for (int a = 0; a < count; a++) {
            strayCount += strays[a].length;
            for (int winner : winners[a]) {
                won[winner]++;
                if (winner == a) wonCorrectly[a]++;
            }
        }
        float usualStray = Float.NEGATIVE_INFINITY;
        float highStray = Float.NEGATIVE_INFINITY;
        if (strayCount > 0) {
            float[] sorted = new float[strayCount];
            int next = 0;
            for (float[] scores : strays) for (float score : scores) sorted[next++] = score;
            Arrays.sort(sorted);
            usualStray = quantile(sorted, 0.6f);
            highStray = quantile(sorted, 0.95f);
        }
        for (int a = 0; a < count; a++) {
            precision[a] = won[a] == 0 ? 0 : wonCorrectly[a] / (float) won[a];
            coherence[a] = wonCorrectly[a] / (float) own[a].length;
            highThreshold[a] = Math.max(quantile(own[a], 0.2f), highStray);
            reviewThreshold[a] = Math.max(quantile(own[a], 0.05f), usualStray);
        }
    }

    /** A folder whose own pictures mostly look like they belong elsewhere cannot guide sorting. */
    boolean isMixed(int album) {
        return vectors[album].length >= ENOUGH_TO_JUDGE && coherence[album] < MIN_COHERENCE;
    }

    Match classify(FeatureRecord candidate) {
        float[] vector = center(candidate.vector);
        float[][] candidateFaces = centerFaces(candidate);
        float[] scores = new float[vectors.length];
        Integer[] order = new Integer[scores.length];
        for (int a = 0; a < scores.length; a++) {
            scores[a] = score(vector, candidateFaces, candidate, a, -1);
            order[a] = a;
        }
        Arrays.sort(order, (a, b) -> Float.compare(scores[b], scores[a]));
        int best = order[0];
        float bestScore = scores[best];
        float second = order.length > 1 ? scores[order[1]] : Float.NEGATIVE_INFINITY;
        int[] closest = new int[Math.min(CLOSEST, order.length)];
        for (int i = 0; i < closest.length; i++) closest[i] = order[i];
        Level level = Level.NONE;
        if (bestScore >= highThreshold[best] && bestScore - second >= HIGH_MARGIN
                && precision[best] >= MIN_PRECISION) level = Level.HIGH;
        else if (bestScore >= reviewThreshold[best]) level = Level.REVIEW;
        return new Match(best, bestScore, level, closest);
    }

    /** Nearest examples keep varied albums matchable; the centre keeps one odd example from winning. */
    private float score(float[] vector, float[][] candidateFaces, FeatureRecord candidate, int album, int skip) {
        float[][] examples = vectors[album];
        boolean useText = candidate.tokens.size() >= MIN_TOKENS;
        float[] nearest = new float[NEIGHBOURS];
        float[] nearestText = new float[NEIGHBOURS];
        Arrays.fill(nearest, Float.NEGATIVE_INFINITY);
        for (int e = 0; e < examples.length; e++) {
            if (e == skip) continue;
            insert(nearest, dot(vector, examples[e]));
            if (useText) insert(nearestText, textOverlap(candidate, records[album][e]));
        }
        int k = Math.min(NEIGHBOURS, examples.length - (skip >= 0 ? 1 : 0));
        float near = 0;
        float text = 0;
        for (int i = 0; i < k; i++) {
            near += nearest[i] / k;
            text += nearestText[i] / k;
        }
        float[] sum = sums[album];
        float along = 0;
        float norm = 0;
        for (int i = 0; i < vector.length; i++) {
            float value = skip >= 0 ? sum[i] - examples[skip][i] : sum[i];
            along += vector[i] * value;
            norm += value * value;
        }
        float centre = norm == 0 ? 0 : along / (float) Math.sqrt(norm);
        float visual = near * 0.6f + centre * 0.4f;
        float look = useText ? visual * 0.7f + text * 0.3f : visual;
        if (candidateFaces.length == 0) return look;
        return look + faceMatch(candidateFaces, album, skip, k);
    }

    /** How consistently the faces in a picture turn up in an album. */
    private float faceMatch(float[][] own, int album, int skip, int k) {
        float[] nearest = new float[NEIGHBOURS];
        for (int e = 0; e < records[album].length; e++) {
            if (e == skip) continue;
            float best = 0;
            for (float[] face : own) {
                for (float[] other : faces[album][e]) best = Math.max(best, dot(face, other));
            }
            insert(nearest, best);
        }
        k = Math.min(k, FACE_NEIGHBOURS);
        float sum = 0;
        for (int i = 0; i < k; i++) sum += nearest[i];
        return sum / k;
    }

    private float textOverlap(FeatureRecord candidate, FeatureRecord example) {
        float shared = 0;
        float all = 0;
        for (String token : candidate.tokens) {
            Float weight = tokenWeight.get(token);
            if (weight == null) continue; // Never seen in any album, so it favours none.
            all += weight;
            if (example.tokens.contains(token)) shared += weight;
        }
        return all == 0 ? 0 : shared / all;
    }

    private float[][] centerFaces(FeatureRecord record) {
        float[][] result = new float[record.faces.size()][];
        for (int f = 0; f < result.length; f++) {
            float[] face = record.faces.get(f).clone();
            if (faceMean.length == face.length) for (int i = 0; i < face.length; i++) face[i] -= faceMean[i];
            normalize(face);
            result[f] = face;
        }
        return result;
    }

    private float[] center(float[] source) {
        float[] result = new float[source.length];
        for (int i = 0; i < result.length; i++) result[i] = source[i] - mean[i];
        normalize(result);
        return result;
    }

    private static void insert(float[] descending, float value) {
        for (int i = 0; i < descending.length; i++) {
            if (value > descending[i]) {
                float shifted = descending[i];
                descending[i] = value;
                value = shifted;
            }
        }
    }

    private static float quantile(float[] sorted, float q) {
        return sorted[Math.round(q * (sorted.length - 1))];
    }

    private static float dot(float[] a, float[] b) {
        float sum = 0;
        for (int i = 0; i < a.length; i++) sum += a[i] * b[i];
        return sum;
    }

    static void normalize(float[] vector) {
        float norm = (float) Math.sqrt(dot(vector, vector));
        if (norm > 0) for (int i = 0; i < vector.length; i++) vector[i] /= norm;
    }
}
