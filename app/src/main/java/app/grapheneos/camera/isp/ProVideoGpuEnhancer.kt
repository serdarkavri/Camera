package app.grapheneos.camera.isp

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * FAZ 34: Sıfır Harici Kütüphaneli Adreno GPU Arka Plan Pro Video Geliştirici.
 * - `MediaExtractor` + `MediaCodec` + `EGL14/GLES20` Fragment Shader + `MediaMuxer` ile
 *   çekim sonrası videoları arka planda mikro-netlik, beyaz dengesi, parlama omuzu ve
 *   kontrastla işler, ses kanalını kayıpsız aktarır.
 * - 10-bit HLG / PQ HDR videoları tespit edip 8-bit SDR shader ile bozmadan güvenle atlar.
 */
object ProVideoGpuEnhancer {
    private const val TAG = "ProVideoGpuFaz34"

    private const val VERTEX_SHADER = """
        uniform mat4 uMVPMatrix;
        uniform mat4 uSTMatrix;
        attribute vec4 aPosition;
        attribute vec4 aTextureCoord;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = uMVPMatrix * aPosition;
            vTexCoord = (uSTMatrix * aTextureCoord).xy;
        }
    """

    private const val FRAGMENT_SHADER = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 vTexCoord;
        uniform samplerExternalOES sTexture;
        uniform vec2 uTexelSize;
        uniform vec3 uWb;
        uniform float uExposure;
        uniform float uContrast;
        uniform float uClarity;
        uniform float uHiRolloff;
        uniform float uSat;

        float luma(vec3 c) {
            return dot(c, vec3(0.2126, 0.7152, 0.0722));
        }

        void main() {
            vec3 c = texture2D(sTexture, vTexCoord).rgb;

            // 5-tap gürültü-kapılı optik mikro-keskinlik (düz alan gürültüsünü büyütmez)
            vec3 cL = texture2D(sTexture, vTexCoord + vec2(-uTexelSize.x, 0.0)).rgb;
            vec3 cR = texture2D(sTexture, vTexCoord + vec2( uTexelSize.x, 0.0)).rgb;
            vec3 cU = texture2D(sTexture, vTexCoord + vec2(0.0, -uTexelSize.y)).rgb;
            vec3 cD = texture2D(sTexture, vTexCoord + vec2(0.0,  uTexelSize.y)).rgb;
            vec3 avg4 = 0.25 * (cL + cR + cU + cD);
            float y0 = luma(c);
            float det = y0 - luma(avg4);
            float ad = abs(det);
            float gate = smoothstep(0.005, 0.016, ad) * (1.0 - smoothstep(0.12, 0.21, ad));
            float lGate = smoothstep(0.05, 0.13, y0) * (1.0 - smoothstep(0.89, 0.98, y0));
            float boost = clamp(det * (uClarity * 1.35) * gate * lGate, -0.068, 0.068);
            c = clamp(c + vec3(boost), 0.0, 1.0);

            // Beyaz dengesi & pozlama
            c = max(c * uWb * uExposure, vec3(0.0));

            // Parlak alan yeşil sapmasını yumuşat + pürüzsüz parlama omuzu
            float y1 = luma(c);
            if (y1 > 0.55) {
                float maxRb = max(c.r, c.b);
                float gOver = max(c.g - maxRb * 1.02, 0.0);
                c.g -= gOver * 0.45 * smoothstep(0.55, 0.85, y1);
            }
            float shoulder = 1.0 - 0.28 * uHiRolloff;
            if (y1 > shoulder) {
                float hr = max(0.02, 1.0 - shoulder);
                float ex = y1 - shoulder;
                float mapped = shoulder + (hr * ex) / (hr + ex);
                c *= mapped / max(y1, 1e-4);
            }

            // Nazik orta-ton kontrast + doğal doygunluk
            c = clamp((c - 0.5) * uContrast + 0.5, 0.0, 1.0);
            float y2 = luma(c);
            c = clamp(mix(vec3(y2), c, uSat), 0.0, 1.0);

            gl_FragColor = vec4(c, 1.0);
        }
    """

    sealed class VideoEnhanceResult {
        data class Success(val file: File) : VideoEnhanceResult()
        object SkippedHdr10Bit : VideoEnhanceResult()
        object SkippedTooLong : VideoEnhanceResult()
        data class Failed(val reason: String) : VideoEnhanceResult()
    }

    fun enhanceVideoToTempFile(
        context: Context,
        inputUri: Uri,
        directives: GeminiAiDirectorClient.VideoGradeDirectives
    ): File? = (enhanceVideoWithStatus(context, inputUri, directives) as? VideoEnhanceResult.Success)?.file

    /**
     * Başarılı olursa işlenmiş geçici MP4 dosyasını `Success(file)` olarak döner;
     * 10-bit HLG/PQ HDR veya >90sn kliplerde açık durum kodu döner (arayüz asla kuyrukta asılı kalmaz!).
     */
    fun enhanceVideoWithStatus(
        context: Context,
        inputUri: Uri,
        directives: GeminiAiDirectorClient.VideoGradeDirectives
    ): VideoEnhanceResult {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var eglState: EglHelper? = null
        var frameSync: OutputSurfaceHelper? = null
        val outFile = File(context.cacheDir, "pro_vid_${System.currentTimeMillis()}.mp4")

        try {
            val retriever = MediaMetadataRetriever()
            var rotationDeg = 0
            var durationMs = 0L
            try {
                retriever.setDataSource(context, inputUri)
                rotationDeg = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } catch (_: Exception) {
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }

            // Pil ve depolama koruması: 90 saniyeden uzun kliplerde arka plan yeniden kodlamasını atla
            if (durationMs > 90_000L) {
                Log.i(TAG, "Video 90sn'den uzun ($durationMs ms), orijinal korunuyor.")
                return VideoEnhanceResult.SkippedTooLong
            }

            extractor.setDataSource(context, inputUri, null)
            var videoTrack = -1
            var audioTrack = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoTrack == -1) {
                    videoTrack = i
                    videoFormat = fmt
                } else if (mime.startsWith("audio/") && audioTrack == -1) {
                    audioTrack = i
                    audioFormat = fmt
                }
            }

            val vFmt = videoFormat ?: return VideoEnhanceResult.Failed("Video kanalı yok")
            // 10-bit HLG (7) / PQ (6) HDR koruması: 8-bit SDR GLES shader ile 10-bit HDR videoyu ASLA bozma!
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && vFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                val transfer = vFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                if (transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084) {
                    Log.i(TAG, "10-bit HDR (transfer=$transfer) tespit edildi, orijinal 10-bit kayıt korunuyor.")
                    return VideoEnhanceResult.SkippedHdr10Bit
                }
            }

            val width = vFmt.getInteger(MediaFormat.KEY_WIDTH)
            val height = vFmt.getInteger(MediaFormat.KEY_HEIGHT)
            val fps = if (vFmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                vFmt.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(24, 60)
            } else {
                30
            }
            val origBitrate = if (vFmt.containsKey(MediaFormat.KEY_BIT_RATE)) vFmt.getInteger(MediaFormat.KEY_BIT_RATE) else 0
            val defaultBitrate = if (width >= 3800 || height >= 3800) {
                if (fps >= 55) 52_000_000 else 42_000_000
            } else {
                if (fps >= 55) 26_000_000 else 20_000_000
            }
            val bitrate = maxOf(origBitrate, defaultBitrate)

            val outFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder = enc
            enc.configure(outFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encInputSurface = enc.createInputSurface()
            enc.start()

            val egl = EglHelper(encInputSurface)
            eglState = egl
            egl.makeCurrent()

            val shader = ShaderProgram(width, height, directives.clamped())
            val outSurf = OutputSurfaceHelper(shader.textureId)
            frameSync = outSurf

            val decMime = vFmt.getString(MediaFormat.KEY_MIME) ?: return VideoEnhanceResult.Failed("MIME yok")
            val dec = MediaCodec.createDecoderByType(decMime)
            decoder = dec
            dec.configure(vFmt, outSurf.surface, null, 0)
            dec.start()

            val mx = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mx
            if (rotationDeg != 0) mx.setOrientationHint(rotationDeg)

            extractor.selectTrack(videoTrack)

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var muxerStarted = false
            var muxVideoTrack = -1
            var muxAudioTrack = -1

            var inputDone = false
            var decodeDone = false
            var encodeDone = false

            while (!encodeDone) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime
                                dec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                if (!decodeDone) {
                    val outIdx = dec.dequeueOutputBuffer(decInfo, 10_000L)
                    if (outIdx >= 0) {
                        val doRender = decInfo.size > 0
                        val eos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        dec.releaseOutputBuffer(outIdx, doRender)
                        if (doRender) {
                            if (outSurf.awaitNewImage(2500L)) {
                                shader.draw(outSurf.surfaceTexture)
                                egl.setPresentationTime(decInfo.presentationTimeUs * 1000L)
                                egl.swapBuffers()
                            }
                        }
                        if (eos) {
                            decodeDone = true
                            enc.signalEndOfInputStream()
                        }
                    }
                }

                // Drain encoder
                while (true) {
                    val encIdx = enc.dequeueOutputBuffer(encInfo, if (decodeDone) 10_000L else 0L)
                    if (encIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    } else if (encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            muxVideoTrack = mx.addTrack(enc.outputFormat)
                            if (audioTrack >= 0 && audioFormat != null) {
                                muxAudioTrack = mx.addTrack(audioFormat)
                            }
                            mx.start()
                            muxerStarted = true
                        }
                    } else if (encIdx >= 0) {
                        val encData = enc.getOutputBuffer(encIdx)
                        if (encData != null && encInfo.size > 0 && muxerStarted &&
                            (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            encData.position(encInfo.offset)
                            encData.limit(encInfo.offset + encInfo.size)
                            mx.writeSampleData(muxVideoTrack, encData, encInfo)
                        }
                        val eos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        enc.releaseOutputBuffer(encIdx, false)
                        if (eos) {
                            encodeDone = true
                            break
                        }
                    }
                }
            }

            // Ses kanalını kayıpsız aktar
            if (muxerStarted && audioTrack >= 0 && muxAudioTrack >= 0) {
                extractor.unselectTrack(videoTrack)
                extractor.selectTrack(audioTrack)
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val aBuf = ByteBuffer.allocateDirect(256 * 1024)
                val aInfo = MediaCodec.BufferInfo()
                while (true) {
                    aBuf.clear()
                    val sz = extractor.readSampleData(aBuf, 0)
                    if (sz < 0) break
                    aInfo.offset = 0
                    aInfo.size = sz
                    aInfo.presentationTimeUs = extractor.sampleTime
                    aInfo.flags = extractor.sampleFlags
                    mx.writeSampleData(muxAudioTrack, aBuf, aInfo)
                    extractor.advance()
                }
            }

            try { if (muxerStarted) mx.stop() } catch (_: Exception) {}
            try { mx.release() } catch (_: Exception) {}
            muxer = null

            if (outFile.exists() && outFile.length() > 16_384L) {
                return VideoEnhanceResult.Success(outFile)
            }
            outFile.delete()
            return VideoEnhanceResult.Failed("Çıktı boş")
        } catch (e: Exception) {
            Log.w(TAG, "GPU video geliştirme atlandı (orijinal korunuyor)", e)
            try { outFile.delete() } catch (_: Exception) {}
            return VideoEnhanceResult.Failed(e.javaClass.simpleName)
        } finally {
            try { decoder?.stop(); decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { frameSync?.release() } catch (_: Exception) {}
            try { eglState?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private class OutputSurfaceHelper(textureId: Int) : SurfaceTexture.OnFrameAvailableListener {
        val surfaceTexture = SurfaceTexture(textureId)
        val surface = Surface(surfaceTexture)
        private val lock = ReentrantLock()
        private val cond = lock.newCondition()
        private var frameAvailable = false

        init {
            surfaceTexture.setOnFrameAvailableListener(this)
        }

        override fun onFrameAvailable(st: SurfaceTexture?) {
            lock.withLock {
                frameAvailable = true
                cond.signalAll()
            }
        }

        fun awaitNewImage(timeoutMs: Long): Boolean {
            lock.withLock {
                var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (!frameAvailable && remaining > 0L) {
                    remaining = cond.awaitNanos(remaining)
                }
                if (!frameAvailable) return false
                frameAvailable = false
            }
            surfaceTexture.updateTexImage()
            return true
        }

        fun release() {
            try { surface.release() } catch (_: Exception) {}
            try { surfaceTexture.release() } catch (_: Exception) {}
        }
    }

    private class EglHelper(surface: Surface) {
        private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        init {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val vers = IntArray(2)
            EGL14.eglInitialize(display, vers, 0, vers, 1)
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0)
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
        }

        fun makeCurrent() {
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
        }

        fun setPresentationTime(nsecs: Long) {
            EGLExt.eglPresentationTimeANDROID(display, eglSurface, nsecs)
        }

        fun swapBuffers() {
            EGL14.eglSwapBuffers(display, eglSurface)
        }

        fun release() {
            if (display !== EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, eglSurface)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(display)
            }
            display = EGL14.EGL_NO_DISPLAY
            context = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private class ShaderProgram(
        width: Int,
        height: Int,
        private val d: GeminiAiDirectorClient.VideoGradeDirectives
    ) {
        val textureId: Int
        private val program: Int
        private val aPos: Int
        private val aTex: Int
        private val uMvp: Int
        private val uSt: Int
        private val uTexel: Int
        private val uWb: Int
        private val uExp: Int
        private val uCon: Int
        private val uClar: Int
        private val uHi: Int
        private val uSat: Int
        private val mvpMatrix = FloatArray(16)
        private val stMatrix = FloatArray(16)
        private val texelW = 1.0f / width.coerceAtLeast(1)
        private val texelH = 1.0f / height.coerceAtLeast(1)
        private val quadBuf: FloatBuffer

        init {
            val verts = floatArrayOf(
                -1f, -1f, 0f, 0f, 0f,
                 1f, -1f, 0f, 1f, 0f,
                -1f,  1f, 0f, 0f, 1f,
                 1f,  1f, 0f, 1f, 1f
            )
            quadBuf = ByteBuffer.allocateDirect(verts.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .put(verts)
            quadBuf.position(0)

            val vsh = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
            val fsh = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
            program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vsh)
            GLES20.glAttachShader(program, fsh)
            GLES20.glLinkProgram(program)

            aPos = GLES20.glGetAttribLocation(program, "aPosition")
            aTex = GLES20.glGetAttribLocation(program, "aTextureCoord")
            uMvp = GLES20.glGetUniformLocation(program, "uMVPMatrix")
            uSt = GLES20.glGetUniformLocation(program, "uSTMatrix")
            uTexel = GLES20.glGetUniformLocation(program, "uTexelSize")
            uWb = GLES20.glGetUniformLocation(program, "uWb")
            uExp = GLES20.glGetUniformLocation(program, "uExposure")
            uCon = GLES20.glGetUniformLocation(program, "uContrast")
            uClar = GLES20.glGetUniformLocation(program, "uClarity")
            uHi = GLES20.glGetUniformLocation(program, "uHiRolloff")
            uSat = GLES20.glGetUniformLocation(program, "uSat")

            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            textureId = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            Matrix.setIdentityM(mvpMatrix, 0)
            GLES20.glViewport(0, 0, width, height)
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            return s
        }

        fun draw(st: SurfaceTexture) {
            st.getTransformMatrix(stMatrix)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

            quadBuf.position(0)
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 20, quadBuf)
            GLES20.glEnableVertexAttribArray(aPos)
            quadBuf.position(3)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 20, quadBuf)
            GLES20.glEnableVertexAttribArray(aTex)

            GLES20.glUniformMatrix4fv(uMvp, 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(uSt, 1, false, stMatrix, 0)
            GLES20.glUniform2f(uTexel, texelW, texelH)
            GLES20.glUniform3f(uWb, d.wbR, d.wbG, d.wbB)
            GLES20.glUniform1f(uExp, d.exposureGain)
            GLES20.glUniform1f(uCon, d.contrast)
            GLES20.glUniform1f(uClar, d.clarity)
            GLES20.glUniform1f(uHi, d.highlightRolloff)
            GLES20.glUniform1f(uSat, d.saturation)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glFinish()
        }
    }
}
