package dev.comfyfluffy.caustica.rt;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Matrix conventions at the Distant Horizons boundary.
 *
 * <p>DH's API accepts and returns row-major {@code float[16]} arrays; JOML and the generated shader
 * serializers are column-major. Converting in exactly two named places keeps the transpose from being
 * applied twice (or not at all) somewhere in between.
 */
public final class DhProjectionMath {
    private DhProjectionMath() {
    }

    /** Build a column-major matrix from DH's row-major array. */
    public static Matrix4f fromRows(float[] rows, Matrix4f destination) {
        if (rows.length != 16) {
            throw new IllegalArgumentException("4x4 matrix required");
        }
        destination.set(rows).transpose();
        if (!destination.isFinite()) {
            throw new IllegalArgumentException("Invalid DH projection");
        }
        return destination;
    }

    /**
     * The frame's projection with the LOD jitter applied, in the same units DH expects: a projection
     * translation of {@code -2·jitter/size}, i.e. the NDC shift the ray tracer's pixel centres already
     * carry. DH culls and builds its sections against this matrix, so a mismatched jitter would make the
     * far field's edges disagree with the traced image by the jitter amplitude.
     */
    public static Matrix4f jittered(Matrix4fc projection, float x, float y, int width, int height,
                                    Matrix4f destination) {
        return destination.translation(-2 * x / width, -2 * y / height, 0).mul(projection);
    }
}
