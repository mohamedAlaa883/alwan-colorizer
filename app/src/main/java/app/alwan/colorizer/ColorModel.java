package app.alwan.colorizer;

import android.content.Context;
import android.content.res.AssetFileDescriptor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

/** Runs the colourisation network on the phone with ONNX Runtime. */
final class ColorModel implements FrameColorizer.Model {
    private final OrtEnvironment environment;
    private final OrtSession session;

    ColorModel(Context context) throws IOException, OrtException {
        File file = unpack(context);
        environment = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors())));
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        session = environment.createSession(file.getAbsolutePath(), options);
    }

    /** ONNX Runtime reads from a real file, so copy the model out of the APK the first time. */
    private static File unpack(Context context) throws IOException {
        long length;
        try (AssetFileDescriptor asset = context.getAssets().openFd("model.onnx")) {
            length = asset.getLength();
        }
        File file = new File(context.getFilesDir(), "model.onnx");
        if (file.length() == length) return file;
        File partial = new File(context.getFilesDir(), "model.part");
        try (InputStream in = context.getAssets().open("model.onnx");
             OutputStream out = new FileOutputStream(partial)) {
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        }
        if (!partial.renameTo(file)) throw new IOException("تعذر تجهيز الموديل (مساحة التخزين؟)");
        return file;
    }

    private static FloatBuffer direct(float[] values) {
        FloatBuffer buffer = ByteBuffer.allocateDirect(values.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        buffer.put(values);
        ((Buffer) buffer).rewind();
        return buffer;
    }

    @Override
    public void run(float[] l, float[] hintAb, float[] mask, int n, float[] out) throws OrtException {
        try (OnnxTensor lTensor = OnnxTensor.createTensor(environment, direct(l), new long[] {1, 1, n, n});
             OnnxTensor abTensor = OnnxTensor.createTensor(environment, direct(hintAb), new long[] {1, 2, n, n});
             OnnxTensor maskTensor = OnnxTensor.createTensor(environment, direct(mask), new long[] {1, 1, n, n})) {
            Map<String, OnnxTensor> inputs = new HashMap<>();
            inputs.put("L", lTensor);
            inputs.put("ab_hint", abTensor);
            inputs.put("mask", maskTensor);
            try (OrtSession.Result result = session.run(inputs)) {
                ((OnnxTensor) result.get(0)).getFloatBuffer().get(out);
            }
        }
    }
}
