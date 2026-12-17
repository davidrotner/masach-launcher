package io.github.davidrotner.masach.diag.nativesmoke;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;
import android.view.Gravity;
import android.widget.TextView;

import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.EncodedImage;
import org.webrtc.HardwareVideoDecoderFactory;
import org.webrtc.HardwareVideoEncoderFactory;
import org.webrtc.JavaI420Buffer;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.PlatformSoftwareVideoDecoderFactory;
import org.webrtc.VideoCodecInfo;
import org.webrtc.VideoCodecStatus;
import org.webrtc.VideoDecoder;
import org.webrtc.VideoDecoderFactory;
import org.webrtc.VideoEncoder;
import org.webrtc.VideoEncoderFactory;
import org.webrtc.VideoFrame;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Isolated, test-only Android diagnostic for the pinned WebRTC AAR on ARM32.
 *
 * It never creates a PeerConnection, media track, data channel, audio/video
 * source, network socket, capture session or UI screenshot. It only drives:
 * - EglBase pbuffer + GLES string query,
 * - PeerConnectionFactory initialization with default video encoder/decoder
 *   factories,
 * - one local synthetic I420 frame through the Java-visible hardware MediaCodec
 *   encoder/decoder wrappers, with receiver-side byte-buffer decoding.
 *
 * Results are flushed line-by-line to logcat tag NativeSmokeDiag and to
 * files/native-smoke-result.txt inside the diagnostic's private data dir.
 */
public final class NativeSmokeActivity extends Activity {
    private static final String TAG = "NativeSmokeDiag";
    private static final String RESULT_FILE = "native-smoke-result.txt";
    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;
    private static final int MAX_ENCODE_FRAMES = 2;
    private static final long ENCODE_WAIT_MS = 3000L;
    private static final long DECODE_WAIT_MS = 6000L;
    private static final AtomicBoolean PROCESS_STARTED = new AtomicBoolean(false);

    private final Object writeLock = new Object();
    private TextView statusView;
    private PrintWriter resultWriter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        statusView = new TextView(this);
        statusView.setBackgroundColor(Color.BLACK);
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(18f);
        statusView.setGravity(Gravity.CENTER_VERTICAL);
        statusView.setPadding(32, 32, 32, 32);
        statusView.setText("native smoke running");
        setContentView(statusView);

        if (PROCESS_STARTED.compareAndSet(false, true)) {
            Thread worker = new Thread(this::runSuite, "native-smoke-worker");
            worker.start();
        }
    }

    private void record(String line) {
        synchronized (writeLock) {
            Log.i(TAG, line);
            if (resultWriter != null) {
                resultWriter.println(line);
                resultWriter.flush();
            }
        }
        runOnUiThread(() -> statusView.setText(line));
    }

    private void runSuite() {
        File outFile = new File(getFilesDir(), RESULT_FILE);
        try {
            resultWriter = new PrintWriter(
                    new OutputStreamWriter(new FileOutputStream(outFile, false), StandardCharsets.UTF_8),
                    true);
        } catch (Throwable t) {
            Log.e(TAG, "cannot open result file", t);
            return;
        }
        boolean suiteOk = false;
        try {
            record("STATUS=RUNNING");
            recordEnvironment();
            suiteOk = runNativeAndCodecChecks();
        } catch (Throwable t) {
            record("SUITE_EXCEPTION=" + describe(t));
            Log.e(TAG, "suite failed", t);
        } finally {
            record("SUITE_OK=" + suiteOk);
            record("STATUS=DONE");
            synchronized (writeLock) {
                resultWriter.close();
            }
        }
    }

    private void recordEnvironment() {
        try {
            PackageManager pm = getPackageManager();
            PackageInfo pi = pm.getPackageInfo(getPackageName(), PackageManager.GET_PERMISSIONS);
            ApplicationInfo app = getApplicationInfo();
            String[] requested = pi.requestedPermissions;
            record("PACKAGE=" + getPackageName());
            record("VERSION_NAME=" + pi.versionName);
            record("VERSION_CODE=" + pi.getLongVersionCode());
            record("DEBUGGABLE=" + ((app.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0));
            record("REQUESTED_PERMISSIONS=" + (requested == null ? 0 : requested.length));
            record("PID=" + Process.myPid());
            record("MODEL=" + Build.MODEL);
            record("DEVICE=" + Build.DEVICE);
            record("SDK=" + Build.VERSION.SDK_INT);
            record("SUPPORTED_ABIS=" + String.join(",", Build.SUPPORTED_ABIS));
            record("SUPPORTED_32_BIT_ABIS=" + String.join(",", Build.SUPPORTED_32_BIT_ABIS));
            record("OS_ARCH=" + System.getProperty("os.arch"));
            record("MAPS_JINGLE_BEFORE=" + mapsMatch("libjingle_peerconnection_so.so"));
        } catch (Throwable t) {
            record("ENV_ERROR=" + describe(t));
        }
    }

    private boolean runNativeAndCodecChecks() {
        EglBase egl = null;
        PeerConnectionFactory factory = null;
        boolean nativeInitOk = false;
        boolean eglOk = false;
        boolean factoryOk = false;
        boolean codecOk = false;

        try {
            record("STEP=EGL");
            try {
                egl = EglBase.create();
                record("EGL_CLASS=" + egl.getClass().getName());
                egl.createDummyPbufferSurface();
                egl.makeCurrent();
                record("EGL_HAS_SURFACE=" + egl.hasSurface());
                record("EGL_SURFACE_DIMS=" + egl.surfaceWidth() + "x" + egl.surfaceHeight());
                record("GL_VENDOR=" + GLES20.glGetString(GLES20.GL_VENDOR));
                record("GL_RENDERER=" + GLES20.glGetString(GLES20.GL_RENDERER));
                record("GL_VERSION=" + GLES20.glGetString(GLES20.GL_VERSION));
                egl.releaseSurface();
                egl.detachCurrent();
                eglOk = true;
            } catch (Throwable t) {
                record("EGL_ERROR=" + describe(t));
            }
            record("EGL_OK=" + eglOk);

            record("STEP=NATIVE_INIT");
            try {
                PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions
                                .builder(getApplicationContext())
                                .createInitializationOptions());
                nativeInitOk = true;
                record("MAPS_JINGLE_AFTER_INIT=" + mapsMatch("libjingle_peerconnection_so.so"));
            } catch (Throwable t) {
                record("NATIVE_INIT_ERROR=" + describe(t));
            }
            record("NATIVE_INIT_OK=" + nativeInitOk);
            if (!nativeInitOk) {
                return false;
            }

            record("STEP=FACTORY");
            EglBase.Context eglContext = egl != null ? egl.getEglBaseContext() : null;
            VideoEncoderFactory defaultEncoderFactory = null;
            VideoDecoderFactory defaultDecoderFactory = null;
            try {
                defaultEncoderFactory = new DefaultVideoEncoderFactory(eglContext, true, true);
                defaultDecoderFactory = new DefaultVideoDecoderFactory(eglContext);
                record("DEFAULT_ENCODER_CODECS=" + codecList(defaultEncoderFactory.getSupportedCodecs()));
                record("DEFAULT_DECODER_CODECS=" + codecList(defaultDecoderFactory.getSupportedCodecs()));
                factory = PeerConnectionFactory.builder()
                        .setVideoEncoderFactory(defaultEncoderFactory)
                        .setVideoDecoderFactory(defaultDecoderFactory)
                        .createPeerConnectionFactory();
                long nativePtr = factory.getNativePeerConnectionFactory();
                long ownedPtr = factory.getNativeOwnedFactoryAndThreads();
                factoryOk = nativePtr != 0L && ownedPtr != 0L;
                record("FACTORY_NATIVE_PTR_NONZERO=" + (nativePtr != 0L));
                record("FACTORY_OWNED_PTR_NONZERO=" + (ownedPtr != 0L));
                record("MAPS_JINGLE_AFTER_FACTORY=" + mapsMatch("libjingle_peerconnection_so.so"));
            } catch (Throwable t) {
                record("FACTORY_ERROR=" + describe(t));
            }
            record("FACTORY_OK=" + factoryOk);

            record("STEP=CODEC");
            try {
                codecOk = runLocalCodecPipe();
            } catch (Throwable t) {
                record("CODEC_EXCEPTION=" + describe(t));
            }
            record("CODEC_PIPE_OK=" + codecOk);
            return nativeInitOk && eglOk && factoryOk && codecOk;
        } finally {
            if (factory != null) {
                try {
                    factory.dispose();
                    record("FACTORY_DISPOSED=true");
                } catch (Throwable t) {
                    record("FACTORY_DISPOSE_ERROR=" + describe(t));
                }
            }
            if (egl != null) {
                try {
                    egl.release();
                    record("EGL_RELEASED=true");
                } catch (Throwable t) {
                    record("EGL_RELEASE_ERROR=" + describe(t));
                }
            }
        }
    }

    private boolean runLocalCodecPipe() {
        VideoEncoderFactory hwEncoderFactory = new HardwareVideoEncoderFactory(true, true);
        VideoDecoderFactory hwDecoderFactory = new HardwareVideoDecoderFactory();
        VideoDecoderFactory platformSwDecoderFactory = new PlatformSoftwareVideoDecoderFactory(null);
        record("HW_ENCODER_CODECS=" + codecList(hwEncoderFactory.getSupportedCodecs()));
        record("HW_DECODER_CODECS=" + codecList(hwDecoderFactory.getSupportedCodecs()));
        record("PLATFORM_SW_DECODER_CODECS=" + codecList(platformSwDecoderFactory.getSupportedCodecs()));

        List<VideoCodecInfo> candidates = new ArrayList<>(
                Arrays.asList(hwEncoderFactory.getSupportedCodecs()));
        Collections.sort(candidates, Comparator.comparingInt(NativeSmokeActivity::codecPriority));
        record("CODEC_CANDIDATES_TOTAL=" + candidates.size());

        NamedDecoderFactory[] decoders = new NamedDecoderFactory[] {
                new NamedDecoderFactory("hardware", hwDecoderFactory),
                new NamedDecoderFactory("platform_software", platformSwDecoderFactory)
        };

        int attempts = 0;
        for (VideoCodecInfo encoderCodec : candidates) {
            if (attempts >= 4) {
                break;
            }
            int idx = attempts;
            attempts++;
            String prefix = "CODEC_ATTEMPT_" + idx;
            record(prefix + "_NAME=" + encoderCodec.name + " params=" + encoderCodec.params);
            VideoEncoder encoder = null;
            try {
                encoder = hwEncoderFactory.createEncoder(encoderCodec);
                if (encoder == null) {
                    record(prefix + "_ENCODER_PRESENT=false");
                    continue;
                }
                record(prefix + "_ENCODER_PRESENT=true");
                String impl = "?";
                try {
                    impl = encoder.getImplementationName();
                } catch (Throwable t) {
                    impl = "err:" + describe(t);
                }
                record(prefix + "_ENCODING_IMPL=" + impl);
                record(prefix + "_IS_HARDWARE_ENCODER=" + encoder.isHardwareEncoder());

                BlockingQueue<EncodedData> encodedQueue = new ArrayBlockingQueue<>(8);
                VideoEncoder.Callback encodeCallback = (image, info) -> {
                    EncodedData data = new EncodedData();
                    try {
                        if (image == null || image.buffer == null) {
                            data.error = "null_image_or_buffer";
                        } else {
                            ByteBuffer dup = image.buffer.duplicate();
                            data.bytes = new byte[dup.remaining()];
                            dup.get(data.bytes);
                            data.width = image.encodedWidth;
                            data.height = image.encodedHeight;
                            data.frameType = image.frameType != null
                                    ? image.frameType
                                    : EncodedImage.FrameType.VideoFrameKey;
                            data.qp = image.qp;
                            data.captureTimeNs = image.captureTimeNs;
                        }
                    } catch (Throwable t) {
                        data.error = describe(t);
                    }
                    encodedQueue.offer(data);
                };

                VideoCodecStatus initStatus = encoder.initEncode(
                        new VideoEncoder.Settings(2, WIDTH, HEIGHT, 500, 15, 1, false),
                        encodeCallback);
                record(prefix + "_ENCODE_INIT_STATUS=" + initStatus);
                if (initStatus != VideoCodecStatus.OK) {
                    continue;
                }

                EncodedData encoded = null;
                long inputYSum = -1L;
                for (int frameIdx = 0; frameIdx < MAX_ENCODE_FRAMES && encoded == null; frameIdx++) {
                    JavaI420Buffer i420 = JavaI420Buffer.allocate(WIDTH, HEIGHT);
                    VideoFrame frame = null;
                    try {
                        inputYSum = fillSyntheticI420(i420, WIDTH, HEIGHT, frameIdx);
                        long timestampNs = (frameIdx + 1L) * 33_000_000L;
                        frame = new VideoFrame(i420, 0, timestampNs);
                        EncodedImage.FrameType frameType = frameIdx == 0
                                ? EncodedImage.FrameType.VideoFrameKey
                                : EncodedImage.FrameType.VideoFrameDelta;
                        VideoCodecStatus encodeStatus = encoder.encode(
                                frame,
                                new VideoEncoder.EncodeInfo(
                                        new EncodedImage.FrameType[] { frameType }));
                        record(prefix + "_ENCODE_CALL_" + frameIdx + "_STATUS=" + encodeStatus);
                        if (encodeStatus == VideoCodecStatus.OK) {
                            encoded = encodedQueue.poll(ENCODE_WAIT_MS, TimeUnit.MILLISECONDS);
                            record(prefix + "_ENCODE_CALLBACK_" + frameIdx + "_RECEIVED="
                                    + (encoded != null));
                        }
                    } finally {
                        if (frame != null) {
                            frame.release();
                        } else {
                            i420.release();
                        }
                    }
                }
                record(prefix + "_INPUT_Y_SUM=" + inputYSum);
                if (encoded == null) {
                    record(prefix + "_ENCODED=false");
                    continue;
                }
                if (encoded.error != null) {
                    record(prefix + "_ENCODE_CALLBACK_ERROR=" + encoded.error);
                    continue;
                }
                record(prefix + "_ENCODED=true");
                record(prefix + "_ENCODED_BYTES=" + encoded.bytes.length);
                record(prefix + "_ENCODED_DIM=" + encoded.width + "x" + encoded.height);
                record(prefix + "_ENCODED_FRAME_TYPE=" + encoded.frameType);
                record(prefix + "_ENCODED_DISTINCT_BYTES=" + distinctByteCount(encoded.bytes));
                if (encoded.bytes.length == 0 || encoded.width <= 0 || encoded.height <= 0) {
                    continue;
                }

                boolean decoded = tryDecoders(
                        prefix,
                        encoderCodec.name,
                        encoded,
                        decoders);
                if (decoded) {
                    record("CODEC_PIPE_CODEC=" + encoderCodec.name);
                    record("CODEC_PIPE_ENCODE_IMPL=" + impl);
                    record("CODEC_PIPE_ENCODED_BYTES=" + encoded.bytes.length);
                    return true;
                }
            } catch (Throwable t) {
                record(prefix + "_EXCEPTION=" + describe(t));
            } finally {
                if (encoder != null) {
                    try {
                        record(prefix + "_ENCODER_RELEASE=" + encoder.release());
                    } catch (Throwable t) {
                        record(prefix + "_ENCODER_RELEASE_ERROR=" + describe(t));
                    }
                }
            }
        }
        record("CODEC_TRIES_DONE=" + attempts);
        record("CODEC_PIPE_OK=false");
        return false;
    }

    private boolean tryDecoders(
            String prefix,
            String codecName,
            EncodedData encoded,
            NamedDecoderFactory[] factories) {
        for (NamedDecoderFactory named : factories) {
            String tag = prefix + "_DECODE_" + named.name;
            VideoCodecInfo decoderCodec = findByCodecName(named.factory.getSupportedCodecs(), codecName);
            if (decoderCodec == null) {
                record(tag + "_SUPPORTED=false");
                continue;
            }
            record(tag + "_SUPPORTED=true");
            VideoDecoder decoder = null;
            try {
                decoder = named.factory.createDecoder(decoderCodec);
                if (decoder == null) {
                    record(tag + "_DECODER_PRESENT=false");
                    continue;
                }
                String impl = "?";
                try {
                    impl = decoder.getImplementationName();
                } catch (Throwable t) {
                    impl = "err:" + describe(t);
                }
                record(tag + "_DECODER_PRESENT=true");
                record(tag + "_DECODING_IMPL=" + impl);

                BlockingQueue<DecodedData> decodedQueue = new ArrayBlockingQueue<>(8);
                VideoDecoder.Callback decodeCallback = (frame, decodeTimeMs, qp) -> {
                    DecodedData data = new DecodedData();
                    try {
                        data.decodeTimeMs = decodeTimeMs;
                        data.qp = qp;
                        if (frame == null) {
                            data.frameNull = true;
                        } else {
                            VideoFrame.Buffer buffer = frame.getBuffer();
                            data.width = buffer.getWidth();
                            data.height = buffer.getHeight();
                            data.rotation = frame.getRotation();
                            data.bufferClass = buffer.getClass().getName();
                            if (buffer instanceof VideoFrame.I420Buffer) {
                                data.bufferType = "I420";
                            } else if (buffer instanceof VideoFrame.TextureBuffer) {
                                data.bufferType = "TEXTURE";
                            } else {
                                data.bufferType = buffer.getClass().getSimpleName();
                            }
                            VideoFrame.I420Buffer i420 = buffer.toI420();
                            try {
                                data.i420Width = i420.getWidth();
                                data.i420Height = i420.getHeight();
                                long[] stats = planeStats(
                                        i420.getDataY(),
                                        i420.getStrideY(),
                                        i420.getWidth(),
                                        i420.getHeight());
                                data.ySum = stats[0];
                                data.yMin = (int) stats[1];
                                data.yMax = (int) stats[2];
                                data.ySample0 = (int) stats[3];
                                data.toI420Ok = true;
                            } finally {
                                i420.release();
                            }
                            // Do not release frame here: AndroidVideoDecoder releases it
                            // immediately after onDecodedFrame returns.
                        }
                    } catch (Throwable t) {
                        data.error = describe(t);
                    }
                    decodedQueue.offer(data);
                };

                VideoCodecStatus initStatus = decoder.initDecode(
                        new VideoDecoder.Settings(2, WIDTH, HEIGHT),
                        decodeCallback);
                record(tag + "_DECODE_INIT_STATUS=" + initStatus);
                if (initStatus != VideoCodecStatus.OK) {
                    continue;
                }

                EncodedImage image = EncodedImage.builder()
                        .setBuffer(ByteBuffer.wrap(encoded.bytes), () -> { })
                        .setEncodedWidth(encoded.width)
                        .setEncodedHeight(encoded.height)
                        .setCaptureTimeNs(encoded.captureTimeNs)
                        .setFrameType(encoded.frameType)
                        .setRotation(0)
                        .createEncodedImage();
                DecodedData decoded = null;
                try {
                    VideoCodecStatus decodeStatus = decoder.decode(
                            image,
                            new VideoDecoder.DecodeInfo(false, 0));
                    record(tag + "_DECODE_CALL_STATUS=" + decodeStatus);
                    if (decodeStatus == VideoCodecStatus.OK || decodeStatus == VideoCodecStatus.NO_OUTPUT) {
                        decoded = decodedQueue.poll(DECODE_WAIT_MS, TimeUnit.MILLISECONDS);
                    }
                } finally {
                    image.release();
                }
                record(tag + "_DECODE_CALLBACK_RECEIVED=" + (decoded != null));
                if (decoded == null) {
                    record(tag + "_DECODED=false");
                    continue;
                }
                if (decoded.error != null) {
                    record(tag + "_DECODE_CALLBACK_ERROR=" + decoded.error);
                    continue;
                }
                record(tag + "_FRAME_NULL=" + decoded.frameNull);
                if (decoded.frameNull) {
                    continue;
                }
                record(tag + "_DECODED_DIM=" + decoded.width + "x" + decoded.height);
                record(tag + "_DECODED_ROTATION=" + decoded.rotation);
                record(tag + "_DECODED_BUFFER_TYPE=" + decoded.bufferType);
                record(tag + "_DECODED_BUFFER_CLASS=" + decoded.bufferClass);
                record(tag + "_DECODED_TO_I420_OK=" + decoded.toI420Ok);
                record(tag + "_DECODED_I420_DIM=" + decoded.i420Width + "x" + decoded.i420Height);
                record(tag + "_DECODED_Y_SUM=" + decoded.ySum);
                record(tag + "_DECODED_Y_MIN=" + decoded.yMin);
                record(tag + "_DECODED_Y_MAX=" + decoded.yMax);
                record(tag + "_DECODED_Y_SAMPLE0=" + decoded.ySample0);
                record(tag + "_DECODE_TIME_MS=" + decoded.decodeTimeMs);
                boolean ok = decoded.width == WIDTH
                        && decoded.height == HEIGHT
                        && decoded.toI420Ok
                        && decoded.i420Width == WIDTH
                        && decoded.i420Height == HEIGHT
                        && decoded.yMax > decoded.yMin;
                record(tag + "_DECODED=" + ok);
                if (ok) {
                    record("CODEC_PIPE_DECODE_FACTORY=" + named.name);
                    record("CODEC_PIPE_DECODE_IMPL=" + impl);
                    record("CODEC_PIPE_DECODED_DIM=" + decoded.width + "x" + decoded.height);
                    record("CODEC_PIPE_DECODED_Y_RANGE=" + decoded.yMin + ".." + decoded.yMax);
                    return true;
                }
            } catch (Throwable t) {
                record(tag + "_EXCEPTION=" + describe(t));
            } finally {
                if (decoder != null) {
                    try {
                        record(tag + "_DECODER_RELEASE=" + decoder.release());
                    } catch (Throwable t) {
                        record(tag + "_DECODER_RELEASE_ERROR=" + describe(t));
                    }
                }
            }
        }
        return false;
    }

    private static long fillSyntheticI420(VideoFrame.I420Buffer buffer, int width, int height, int frameIdx) {
        ByteBuffer yPlane = buffer.getDataY();
        int yStride = buffer.getStrideY();
        long ySum = 0L;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int value = (((x / 32) + (y / 32) + frameIdx) & 1) == 0 ? 200 : 50;
                if (x >= 80 + frameIdx * 24 && x < 200 + frameIdx * 24 && y >= 40 && y < 160) {
                    value = 230;
                }
                yPlane.put(y * yStride + x, (byte) value);
                ySum += value;
            }
        }
        int cw = (width + 1) / 2;
        int ch = (height + 1) / 2;
        ByteBuffer uPlane = buffer.getDataU();
        int uStride = buffer.getStrideU();
        for (int y = 0; y < ch; y++) {
            for (int x = 0; x < cw; x++) {
                int value = (((x / 16) + frameIdx) & 1) == 0 ? 90 : 170;
                uPlane.put(y * uStride + x, (byte) value);
            }
        }
        ByteBuffer vPlane = buffer.getDataV();
        int vStride = buffer.getStrideV();
        for (int y = 0; y < ch; y++) {
            for (int x = 0; x < cw; x++) {
                int value = (((y / 16) + frameIdx) & 1) == 0 ? 100 : 180;
                vPlane.put(y * vStride + x, (byte) value);
            }
        }
        return ySum;
    }

    private static long[] planeStats(ByteBuffer data, int stride, int width, int height) {
        long sum = 0L;
        int min = 255;
        int max = 0;
        int first = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int value = data.get(y * stride + x) & 0xFF;
                sum += value;
                if (value < min) min = value;
                if (value > max) max = value;
                if (y == 0 && x == 0) first = value;
            }
        }
        return new long[] {sum, min, max, first};
    }

    private static long distinctByteCount(byte[] bytes) {
        boolean[] seen = new boolean[256];
        int count = 0;
        int limit = Math.min(bytes.length, 65536);
        for (int i = 0; i < limit; i++) {
            int v = bytes[i] & 0xFF;
            if (!seen[v]) {
                seen[v] = true;
                count++;
            }
        }
        return count;
    }

    private static VideoCodecInfo findByCodecName(VideoCodecInfo[] codecs, String name) {
        if (codecs == null) return null;
        for (VideoCodecInfo codec : codecs) {
            if (codec != null && name.equals(codec.name)) {
                return codec;
            }
        }
        return null;
    }

    private static int codecPriority(VideoCodecInfo codec) {
        String name = codec.name;
        if ("H264".equals(name)) {
            String profile = codec.params == null ? null : codec.params.get("profile-level-id");
            return "640c1f".equalsIgnoreCase(profile) ? 2 : 0;
        }
        if ("VP8".equals(name)) return 1;
        if ("VP9".equals(name)) return 3;
        if ("H265".equals(name)) return 4;
        if ("AV1".equals(name)) return 5;
        return 6;
    }

    private static String codecList(VideoCodecInfo[] codecs) {
        if (codecs == null) return "null";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < codecs.length; i++) {
            if (i > 0) sb.append(", ");
            VideoCodecInfo c = codecs[i];
            sb.append(c.name);
            if (c.params != null && !c.params.isEmpty()) {
                sb.append(c.params);
            }
        }
        sb.append("]");
        return sb.toString();
    }

    private static String mapsMatch(String needle) {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/maps"))) {
            int count = 0;
            String first = "";
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains(needle)) {
                    count++;
                    if (first.isEmpty()) {
                        first = line.length() > 240 ? line.substring(0, 240) : line;
                    }
                }
            }
            return "count=" + count + (first.isEmpty() ? "" : " first=" + first);
        } catch (Throwable t) {
            return "error=" + describe(t);
        }
    }

    private static String describe(Throwable t) {
        return t.getClass().getName() + ": " + t.getMessage();
    }

    private static final class NamedDecoderFactory {
        final String name;
        final VideoDecoderFactory factory;

        NamedDecoderFactory(String name, VideoDecoderFactory factory) {
            this.name = name;
            this.factory = factory;
        }
    }

    private static final class EncodedData {
        byte[] bytes;
        int width;
        int height;
        EncodedImage.FrameType frameType;
        Integer qp;
        long captureTimeNs;
        String error;
    }

    private static final class DecodedData {
        boolean frameNull;
        int width;
        int height;
        int rotation;
        Integer decodeTimeMs;
        Integer qp;
        String bufferClass;
        String bufferType;
        boolean toI420Ok;
        int i420Width;
        int i420Height;
        long ySum;
        int yMin;
        int yMax;
        int ySample0;
        String error;
    }
}
