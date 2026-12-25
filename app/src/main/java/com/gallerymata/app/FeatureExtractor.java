package com.gallerymata.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.util.Log;
import android.util.Size;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;

import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

/** Turns a photo or video into a content embedding, plus text for screenshots. Single-threaded. */
final class FeatureExtractor implements AutoCloseable {
    private final Context context;
    private static final String MODEL = "tinyclip_vision.onnx";
    private static final int INPUT = 224;
    private static final int FACES_PER_PHOTO = 4;
    private static final int FACES_PER_FRAME = 2;
    private static final float[] MEAN = {0.48145466f, 0.4578275f, 0.40821073f};
    private static final float[] STD = {0.26862954f, 0.26130258f, 0.27577711f};
    private final OrtEnvironment environment = OrtEnvironment.getEnvironment();
    private final OrtSession session;
    private final TextRecognizer recognizer;
    private final FaceFinder faceFinder;

    FeatureExtractor(Context context) throws IOException, OrtException {
        this.context = context.getApplicationContext();
        session = openModel(this.context, environment, MODEL);
        faceFinder = new FaceFinder(this.context);
        recognizer = TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build());
    }

    static OrtSession openModel(Context context, OrtEnvironment environment, String asset)
            throws IOException, OrtException {
        try (InputStream model = context.getAssets().open(asset);
             OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(Math.min(4, Runtime.getRuntime().availableProcessors()));
            return environment.createSession(model.readAllBytes(), options);
        }
    }

    /** Only the faces, for files whose embedding is already cached. */
    List<float[]> faces(MediaItem item) throws Exception {
        List<float[]> result = new ArrayList<>();
        if (item.video) {
            for (Bitmap frame : frames(item)) result.addAll(faceFinder.find(frame, FACES_PER_FRAME));
        } else {
            result.addAll(faceFinder.find(context.getContentResolver()
                    .loadThumbnail(item.uri, new Size(512, 512), null), FACES_PER_PHOTO));
        }
        return result;
    }

    FeatureRecord extract(MediaItem item) throws Exception {
        if (item.video) return extractVideo(item);
        boolean readText = looksLikeScreenshot(item);
        int side = readText ? 1024 : 512;
        Bitmap bitmap = context.getContentResolver().loadThumbnail(item.uri, new Size(side, side), null);
        Set<String> tokens = readText ? tokens(item.name + " " + recognize(bitmap)) : Collections.emptySet();
        return new FeatureRecord(embed(bitmap), tokens, faceFinder.find(bitmap, FACES_PER_PHOTO));
    }

    private FeatureRecord extractVideo(MediaItem item) throws Exception {
        float[] sum = null;
        List<float[]> faces = new ArrayList<>();
        for (Bitmap frame : frames(item)) {
            float[] vector = embed(frame);
            faces.addAll(faceFinder.find(frame, FACES_PER_FRAME));
            if (sum == null) sum = vector;
            else for (int i = 0; i < sum.length; i++) sum[i] += vector[i];
        }
        if (sum == null) throw new IllegalStateException("영상 프레임을 읽을 수 없습니다");
        AlbumClassifier.normalize(sum);
        return new FeatureRecord(sum, Collections.emptySet(), faces);
    }

    private List<Bitmap> frames(MediaItem item) throws IOException {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, item.uri);
            long durationUs = Math.max(0L, item.durationMs * 1000L);
            List<Bitmap> result = new ArrayList<>();
            for (int tenth : new int[]{1, 5, 9}) {
                Bitmap frame = retriever.getScaledFrameAtTime(durationUs * tenth / 10,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 512, 512);
                if (frame != null) result.add(frame);
            }
            return result;
        } finally {
            retriever.release();
        }
    }

    float[] embed(Bitmap source) throws OrtException {
        int[] pixels = modelPixels(source);
        FloatBuffer input = FloatBuffer.allocate(3 * pixels.length);
        for (int channel = 0; channel < 3; channel++) {
            int shift = 16 - 8 * channel;
            for (int pixel : pixels) {
                input.put((((pixel >> shift) & 0xFF) / 255f - MEAN[channel]) / STD[channel]);
            }
        }
        input.rewind();
        try (OnnxTensor tensor = OnnxTensor.createTensor(environment, input, new long[]{1, 3, INPUT, INPUT});
             OrtSession.Result result = session.run(Collections.singletonMap("pixel_values", tensor))) {
            float[] vector = ((float[][]) result.get(0).getValue())[0];
            AlbumClassifier.normalize(vector);
            return vector;
        }
    }

    /** Centre square at the model's size, the way the model was trained. */
    private static int[] modelPixels(Bitmap source) {
        Bitmap bitmap = source.getConfig() == Bitmap.Config.ARGB_8888
                ? source : source.copy(Bitmap.Config.ARGB_8888, false);
        int side = Math.min(bitmap.getWidth(), bitmap.getHeight());
        bitmap = Bitmap.createBitmap(bitmap, (bitmap.getWidth() - side) / 2, (bitmap.getHeight() - side) / 2, side, side);
        // Halving first avoids the jagged result of one large bilinear step.
        while (side >= INPUT * 2) {
            side /= 2;
            bitmap = Bitmap.createScaledBitmap(bitmap, side, side, true);
        }
        bitmap = Bitmap.createScaledBitmap(bitmap, INPUT, INPUT, true);
        int[] pixels = new int[INPUT * INPUT];
        bitmap.getPixels(pixels, 0, INPUT, 0, 0, INPUT, INPUT);
        return pixels;
    }

    private String recognize(Bitmap bitmap) {
        try {
            return Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)), 15, TimeUnit.SECONDS).getText();
        } catch (Exception error) {
            return ""; // Text is a bonus signal; the embedding alone is still usable.
        }
    }

    /** Text recognition is slow and only helps on captures, so ordinary photos skip it. */
    static boolean looksLikeScreenshot(MediaItem item) {
        String name = (item.name + " " + item.relativePath).toLowerCase(Locale.ROOT);
        return item.mimeType.equals("image/png") || name.contains("screenshot")
                || name.contains("capture") || name.contains("캡처") || name.contains("스크린샷");
    }

    static Set<String> tokens(String text) {
        Set<String> result = new HashSet<>();
        for (String word : text.toLowerCase(Locale.ROOT).split("[^0-9a-z가-힣]+")) {
            // Bare numbers are clocks, dates and prices: they match everywhere and mean nothing.
            if (word.length() >= 2 && !word.matches("[0-9]+")) result.add(word);
        }
        return result;
    }

    @Override public void close() {
        recognizer.close();
        try {
            faceFinder.close();
            session.close();
        } catch (OrtException error) {
            Log.w("GalleryMata", "Cannot close the image model", error);
        }
    }
}
