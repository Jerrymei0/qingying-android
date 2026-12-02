@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.qingying.media.engine

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.qingying.media.model.FillMode

/** GPU compositor: a sharp fitted foreground over a blurred copy of the same video frame. */
class BlurFitEffect(private val output: VideoSize, private val fillMode: FillMode) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        Program(output, fillMode, useHdr)

    private class Program(
        private val output: VideoSize,
        private val fill: FillMode,
        useHdr: Boolean,
    ) : BaseGlShaderProgram(useHdr, 1) {
        private val program: GlProgram = try {
            GlProgram(VERTEX, FRAGMENT).also {
                it.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), 4)
            }
        } catch (error: Exception) {
            throw VideoFrameProcessingException(error)
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            val sourceAspect = inputWidth.toFloat() / inputHeight
            val targetAspect = output.width.toFloat() / output.height
            program.setFloatsUniform("uFitScale", floatArrayOf(
                maxOf(targetAspect / sourceAspect, 1f), maxOf(sourceAspect / targetAspect, 1f)))
            program.setFloatsUniform("uFillScale", floatArrayOf(
                minOf(targetAspect / sourceAspect, 1f), minOf(sourceAspect / targetAspect, 1f)))
            program.setFloatUniform("uMode", when (fill) {
                FillMode.BLUR -> 0f
                FillMode.BLACK -> 1f
                FillMode.CROP -> 2f
            })
            // UV radius is independent of output resolution, including 4K. Twenty-five
            // Gaussian-weighted taps are used only outside the sharp foreground.
            program.setFloatsUniform("uBlurStep", floatArrayOf(0.012f, 0.012f))
            return Size(output.width, output.height)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            } catch (error: Exception) {
                throw VideoFrameProcessingException(error, presentationTimeUs)
            }
        }

        override fun release() {
            try {
                program.delete()
            } catch (error: Exception) {
                throw VideoFrameProcessingException(error)
            } finally {
                super.release()
            }
        }
    }

    companion object {
        private const val VERTEX = """
            attribute vec4 aFramePosition;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexCoord = (aFramePosition.xy + 1.0) * 0.5;
            }
        """
        private const val FRAGMENT = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform vec2 uFitScale;
            uniform vec2 uFillScale;
            uniform vec2 uBlurStep;
            uniform float uMode;
            varying vec2 vTexCoord;
            void main() {
                vec2 foregroundUv = (vTexCoord - 0.5) * uFitScale + 0.5;
                vec2 backgroundUv = (vTexCoord - 0.5) * uFillScale + 0.5;
                if (uMode > 1.5) {
                    gl_FragColor = texture2D(uTexSampler, clamp(backgroundUv, 0.0, 1.0));
                    return;
                }
                if (foregroundUv.x >= 0.0 && foregroundUv.x <= 1.0 &&
                    foregroundUv.y >= 0.0 && foregroundUv.y <= 1.0) {
                    gl_FragColor = texture2D(uTexSampler, foregroundUv);
                    return;
                }
                if (uMode > 0.5) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
                vec3 color = vec3(0.0);
                float weightSum = 0.0;
                for (int x = -2; x <= 2; x++) {
                    for (int y = -2; y <= 2; y++) {
                        vec2 offset = vec2(float(x), float(y));
                        float weight = exp(-dot(offset, offset) * 0.32);
                        color += texture2D(uTexSampler,
                            clamp(backgroundUv + offset * uBlurStep, 0.0, 1.0)).rgb * weight;
                        weightSum += weight;
                    }
                }
                gl_FragColor = vec4(color / weightSum * 0.78, 1.0);
            }
        """
    }
}
