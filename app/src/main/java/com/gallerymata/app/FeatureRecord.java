package com.gallerymata.app;

import java.util.Collections;
import java.util.List;
import java.util.Set;

final class FeatureRecord {
    final float[] vector;
    final Set<String> tokens;
    /** One unit vector per face; empty when there are none. */
    final List<float[]> faces;

    FeatureRecord(float[] vector, Set<String> tokens) { this(vector, tokens, Collections.emptyList()); }

    FeatureRecord(float[] vector, Set<String> tokens, List<float[]> faces) {
        this.faces = faces;
        this.vector = vector;
        this.tokens = tokens == null ? Collections.emptySet() : tokens;
    }
}
