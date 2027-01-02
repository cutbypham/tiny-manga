package com.cutbypham.tinymanga

import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build

/**
 * Zero-bloat GPU readability & sharpening helpers:
 * - ColorMatrixColorFilter (Crisp Ink contrast stretch, Warm Paper sepia tint, Invert)
 * - Hardware mipmaps for downscaled screentone moire suppression
 * - Single-pass AGSL RuntimeShader implementing AMD FidelityFX CAS (API 33+)
 */
object ImageEffects {

    private const val CAS_AGSL_SHADER = """
        uniform shader content;
        uniform float sharpness;

        half4 main(float2 fragCoord) {
            half4 c = content.eval(fragCoord);
            half3 b = content.eval(fragCoord + float2(0.0, -1.0)).rgb;
            half3 d = content.eval(fragCoord + float2(-1.0, 0.0)).rgb;
            half3 e = c.rgb;
            half3 f = content.eval(fragCoord + float2(1.0, 0.0)).rgb;
            half3 h = content.eval(fragCoord + float2(0.0, 1.0)).rgb;

            half3 mn = min(min(min(d, e), min(f, b)), h);
            half3 mx = max(max(max(d, e), max(f, b)), h);

            half3 amp = clamp(min(mn, 1.0 - mx) / max(mx, half3(0.001)), 0.0, 1.0);
            amp = sqrt(amp);

            half peak = -1.0 / mix(8.0, 5.0, sharpness);
            half3 w = amp * peak;
            half3 outRgb = clamp((b * w + d * w + f * w + h * w + e) / (1.0 + 4.0 * w), 0.0, 1.0);
            return half4(outRgb, c.a);
        }
    """

    fun buildColorFilter(
        crispInk: Boolean,
        warmPaper: Boolean,
        invertColors: Boolean
    ): ColorMatrixColorFilter? {
        if (!crispInk && !warmPaper && !invertColors) return null
        val matrix = ColorMatrix()

        if (crispInk) {
            // Black-point / white-point contrast stretch: turns faded gray scans into crisp ink.
            val contrast = 1.24f
            val translate = (-0.5f * contrast + 0.5f) * 255f
            matrix.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        contrast, 0f, 0f, 0f, translate,
                        0f, contrast, 0f, 0f, translate,
                        0f, 0f, contrast, 0f, translate,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }

        if (warmPaper) {
            // Gentle amber/sepia paper tone for 3 AM reading.
            matrix.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        1.0f, 0f, 0f, 0f, 6f,
                        0f, 0.94f, 0f, 0f, 2f,
                        0f, 0f, 0.80f, 0f, -6f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }

        if (invertColors) {
            matrix.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        -1f, 0f, 0f, 0f, 255f,
                        0f, -1f, 0f, 0f, 255f,
                        0f, 0f, -1f, 0f, 255f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }

        return ColorMatrixColorFilter(matrix)
    }

    fun enableMipMap(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) {
            runCatching { bitmap.setHasMipMap(true) }
        }
    }

    fun createCasRenderEffect(percent: Int): RenderEffect? {
        if (percent <= 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        return runCatching {
            val shader = RuntimeShader(CAS_AGSL_SHADER)
            shader.setFloatUniform("sharpness", (percent.coerceIn(0, 100) / 100f))
            RenderEffect.createRuntimeShaderEffect(shader, "content")
        }.getOrNull()
    }
}
