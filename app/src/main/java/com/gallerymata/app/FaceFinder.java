package com.gallerymata.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

/**
 * Finds faces (YuNet) and turns each into a vector that is similar for similar faces (SFace).
 * It never names anyone: vectors are only compared with the user's own folders, on the device.
 */
final class FaceFinder implements AutoCloseable {
    private static final int SIDE = 640;
    private static final int CROP = 112;
    private static final float MIN_SCORE = 0.7f;
    private static final float MIN_WIDTH = 28; // Smaller faces carry too little detail to compare.
    private static final float MAX_OVERLAP = 0.3f;
    /** Where SFace expects the eyes, nose and mouth corners in its crop. */
    private static final float[] TEMPLATE = {38.2946f, 51.6963f, 73.5318f, 51.5014f,
            56.0252f, 71.7366f, 41.5493f, 92.3655f, 70.7299f, 92.2041f};

    private final OrtEnvironment environment = OrtEnvironment.getEnvironment();
    private final OrtSession detector;
    private final OrtSession recognizer;
    private final Paint smooth = new Paint(Paint.FILTER_BITMAP_FLAG);

    FaceFinder(Context context) throws IOException, OrtException {
        detector = FeatureExtractor.openModel(context, environment, "yunet.onnx");
        recognizer = FeatureExtractor.openModel(context, environment, "sface.onnx");
    }

    private static final class Face {
        float score;
        float left;
        float top;
        float width;
        float height;
        final float[] points = new float[10];
    }

    /** Vectors of the largest faces, biggest first. */
    List<float[]> find(Bitmap source, int limit) throws OrtException {
        Bitmap bitmap = source.getConfig() == Bitmap.Config.ARGB_8888
                ? source : source.copy(Bitmap.Config.ARGB_8888, false);
        float scale = SIDE / (float) Math.max(bitmap.getWidth(), bitmap.getHeight());
        Matrix fit = new Matrix();
        fit.setScale(scale, scale);
        List<float[]> result = new ArrayList<>();
        for (Face face : detect(draw(bitmap, fit, SIDE))) {
            if (result.size() == limit) break;
            float[] points = face.points.clone();
            for (int i = 0; i < points.length; i++) points[i] /= scale;
            result.add(describe(draw(bitmap, alignment(points), CROP)));
        }
        return result;
    }

    private Bitmap draw(Bitmap source, Matrix matrix, int side) {
        Bitmap target = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
        new Canvas(target).drawBitmap(source, matrix, smooth);
        return target;
    }

    private List<Face> detect(Bitmap input) throws OrtException {
        List<Face> found = new ArrayList<>();
        try (OnnxTensor tensor = tensor(input, SIDE, true);
             OrtSession.Result output = detector.run(Collections.singletonMap("input", tensor))) {
            for (int stride : new int[]{8, 16, 32}) {
                float[][] cls = grid(output, "cls_" + stride);
                float[][] obj = grid(output, "obj_" + stride);
                float[][] box = grid(output, "bbox_" + stride);
                float[][] points = grid(output, "kps_" + stride);
                int columns = SIDE / stride;
                for (int i = 0; i < cls.length; i++) {
                    float score = (float) Math.sqrt(clamp(cls[i][0]) * clamp(obj[i][0]));
                    if (score < MIN_SCORE) continue;
                    int column = i % columns;
                    int row = i / columns;
                    Face face = new Face();
                    face.score = score;
                    face.width = (float) Math.exp(box[i][2]) * stride;
                    face.height = (float) Math.exp(box[i][3]) * stride;
                    face.left = (column + box[i][0]) * stride - face.width / 2;
                    face.top = (row + box[i][1]) * stride - face.height / 2;
                    for (int p = 0; p < 10; p += 2) {
                        face.points[p] = (points[i][p] + column) * stride;
                        face.points[p + 1] = (points[i][p + 1] + row) * stride;
                    }
                    if (face.width >= MIN_WIDTH) found.add(face);
                }
            }
        }
        found.sort((a, b) -> Float.compare(b.score, a.score));
        List<Face> kept = new ArrayList<>();
        for (Face face : found) {
            boolean repeated = false;
            for (Face other : kept) repeated |= overlap(face, other) > MAX_OVERLAP;
            if (!repeated) kept.add(face);
        }
        kept.sort((a, b) -> Float.compare(b.width * b.height, a.width * a.height));
        return kept;
    }

    private float[] describe(Bitmap crop) throws OrtException {
        try (OnnxTensor tensor = tensor(crop, CROP, false);
             OrtSession.Result output = recognizer.run(Collections.singletonMap("data", tensor))) {
            float[] vector = ((float[][]) output.get(0).getValue())[0];
            AlbumClassifier.normalize(vector);
            return vector;
        }
    }

    /** Raw 0-255 channels; the detector was trained on BGR, the recognizer on RGB. */
    private OnnxTensor tensor(Bitmap bitmap, int side, boolean bgr) throws OrtException {
        int[] pixels = new int[side * side];
        bitmap.getPixels(pixels, 0, side, 0, 0, side, side);
        FloatBuffer data = FloatBuffer.allocate(3 * pixels.length);
        for (int channel = 0; channel < 3; channel++) {
            int shift = bgr ? 8 * channel : 16 - 8 * channel;
            for (int pixel : pixels) data.put((pixel >> shift) & 0xFF);
        }
        data.rewind();
        return OnnxTensor.createTensor(environment, data, new long[]{1, 3, side, side});
    }

    /** Least-squares rotation, scale and shift that puts the landmarks on the template. */
    private static Matrix alignment(float[] points) {
        float[] m = similarity(points, TEMPLATE);
        Matrix matrix = new Matrix();
        matrix.setValues(new float[]{m[0], -m[1], m[2], m[1], m[0], m[3], 0, 0, 1});
        return matrix;
    }

    /** Returns {a, b, dx, dy} for x' = a*x - b*y + dx, y' = b*x + a*y + dy. */
    static float[] similarity(float[] from, float[] to) {
        int count = from.length / 2;
        float fx = 0, fy = 0, tx = 0, ty = 0;
        for (int i = 0; i < count; i++) {
            fx += from[2 * i] / count;
            fy += from[2 * i + 1] / count;
            tx += to[2 * i] / count;
            ty += to[2 * i + 1] / count;
        }
        float a = 0, b = 0, size = 0;
        for (int i = 0; i < count; i++) {
            float x = from[2 * i] - fx, y = from[2 * i + 1] - fy;
            float u = to[2 * i] - tx, v = to[2 * i + 1] - ty;
            a += x * u + y * v;
            b += x * v - y * u;
            size += x * x + y * y;
        }
        a /= Math.max(size, 1e-6f);
        b /= Math.max(size, 1e-6f);
        return new float[]{a, b, tx - a * fx + b * fy, ty - b * fx - a * fy};
    }

    private static float overlap(Face a, Face b) {
        float width = Math.min(a.left + a.width, b.left + b.width) - Math.max(a.left, b.left);
        float height = Math.min(a.top + a.height, b.top + b.height) - Math.max(a.top, b.top);
        if (width <= 0 || height <= 0) return 0;
        float shared = width * height;
        return shared / (a.width * a.height + b.width * b.height - shared);
    }

    private static float[][] grid(OrtSession.Result output, String name) throws OrtException {
        return ((float[][][]) output.get(name).orElseThrow().getValue())[0];
    }

    private static float clamp(float value) { return Math.max(0, Math.min(1, value)); }

    @Override public void close() throws OrtException {
        detector.close();
        recognizer.close();
    }
}
