package app.alwan.colorizer;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int PICK_VIDEO = 1;
    private static final int ASK_STORAGE = 2;

    /** Model input size and how many frames share one run, for fast / balanced / best. */
    private static final int[][] QUALITY = {{176, 8}, {256, 6}, {256, 2}};

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean cancel;
    private volatile boolean working;
    private boolean colorizing;
    private int pending;
    private ColorModel model;

    private Uri input;
    private Uri result;
    private float seconds;
    private int frameWidth;
    private int frameHeight;

    private ImageView picture;
    private SeekBar seek;
    private TextView time;
    private TextView status;
    private EditText codeBox;
    private RadioGroup quality;
    private ProgressBar bar;
    private Button pick;
    private Button reference;
    private Button preview;
    private Button start;
    private Button stop;
    private Button play;
    private Button share;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = dp(16);
        page.setPadding(pad, pad, pad, pad);

        TextView title = label(page, "ألوان — تلوين الفيديو الأبيض والأسود");
        title.setTextSize(20);
        title.setGravity(Gravity.CENTER);

        pick = button(page, "١. اختار فيديو", v -> chooseVideo());

        picture = new ImageView(this);
        picture.setBackgroundColor(Color.rgb(32, 32, 32));
        picture.setScaleType(ImageView.ScaleType.FIT_CENTER);
        page.addView(picture, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(230)));

        time = label(page, "");
        seek = new SeekBar(this);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                seconds = value / 10f;
                time.setText(String.format(Locale.US, "اللحظة المختارة: %.1f ثانية", seconds));
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                showFrame();
            }
        });
        page.addView(seek);

        reference = button(page, "صورة مرجعية (ابعتها لـ Claude)", v -> sendReference());

        label(page, "كود الألوان (اختياري). ممكن تلزق أكتر من كود تحت بعض:");
        codeBox = new EditText(this);
        codeBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        codeBox.setTextDirection(View.TEXT_DIRECTION_LTR);
        codeBox.setGravity(Gravity.TOP | Gravity.LEFT);
        codeBox.setMinLines(3);
        codeBox.setMaxLines(8);
        codeBox.setText(settings().getString("code", ""));
        page.addView(codeBox);
        button(page, "لزق الكود", v -> paste());
        button(page, "امسح الكود", v -> codeBox.setText(""));

        label(page, "الجودة:");
        quality = new RadioGroup(this);
        quality.setOrientation(RadioGroup.HORIZONTAL);
        String[] names = {"سريع", "متوازن", "أجود (بطيء)"};
        for (int i = 0; i < names.length; i++) {
            RadioButton choice = new RadioButton(this);
            choice.setId(100 + i);
            choice.setText(names[i]);
            quality.addView(choice);
        }
        quality.check(101);
        page.addView(quality);

        preview = button(page, "معاينة اللحظة دي بالألوان", v -> showPreview());
        start = button(page, "٢. لوّن الفيديو كله", v -> colorizeVideo());
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        page.addView(bar);
        status = label(page, "اختار فيديو عشان تبدأ. جرّب الأول على مقطع قصير.");
        stop = button(page, "إلغاء", v -> cancel = true);
        play = button(page, "شغّل الفيديو الملوّن", v -> open(Intent.ACTION_VIEW));
        share = button(page, "شارك الفيديو", v -> open(Intent.ACTION_SEND));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        setContentView(scroll);
        refreshButtons();

        // Android may close the app while the user is in another one fetching a colour code.
        String last = settings().getString("video", null);
        if (last != null) openVideo(Uri.parse(last), true);
    }

    @Override
    protected void onPause() {
        super.onPause();
        settings().edit().putString("code", codeBox.getText().toString()).apply();
    }

    @Override
    protected void onDestroy() {
        cancel = true;
        worker.shutdown();
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (working) moveTaskToBack(true);
        else super.onBackPressed();
    }

    // ---- actions -------------------------------------------------------------------------------

    private void chooseVideo() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("video/*");
        startActivityForResult(intent, PICK_VIDEO);
    }

    @Override
    protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (request != PICK_VIDEO || code != RESULT_OK || data == null || data.getData() == null) return;
        Uri chosen = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(chosen, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // Some file apps do not allow it; the video still works until the app is closed.
        }
        openVideo(chosen, false);
    }

    private void openVideo(Uri chosen, boolean reopening) {
        input = null;
        result = null;
        seconds = 0;
        // Queued even when busy: after a restart the picker's answer can arrive while the old video reopens.
        queue("بيفتح الفيديو…", () -> {
            try {
                long length = Frames.durationMs(this, chosen);
                Bitmap frame = Frames.load(this, chosen, 0, 720);
                runOnUiThread(() -> {
                    input = chosen;
                    seek.setMax((int) (length / 100));
                    seek.setProgress(0);
                    time.setText(String.format(Locale.US, "اللحظة المختارة: %.1f ثانية", 0f));
                    show(frame);
                });
                settings().edit().putString("video", chosen.toString()).apply();
                say("الفيديو جاهز. ممكن تلوّنه على طول، أو تظبط الألوان بكود.");
            } catch (Exception e) {
                settings().edit().remove("video").apply();
                if (!reopening) throw e;
                say("اختار فيديو عشان تبدأ.");
            }
        });
    }

    private void showFrame() {
        if (input == null || working) return;
        float at = seconds;
        run("", () -> {
            Bitmap frame = Frames.load(this, input, at, 720);
            runOnUiThread(() -> show(frame));
        });
    }

    private void sendReference() {
        if (!ready() || !canSave()) return;
        float at = seconds;
        run("بيجهّز الصورة المرجعية…", () -> {
            Bitmap frame = Frames.load(this, input, at, 1280);
            Bitmap grid = Frames.reference(frame, at);
            Uri uri = Frames.saveImage(this, grid, "alwan_ref_" + System.currentTimeMillis() + ".jpg");
            runOnUiThread(() -> {
                show(grid);
                String request = requestText(at);
                clipboard().setPrimaryClip(ClipData.newPlainText("alwan", request));
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("image/jpeg");
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.putExtra(Intent.EXTRA_TEXT, request);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(send, "ابعت الصورة"));
            });
            say("الصورة اتحفظت في المعرض (Pictures/Alwan) والطلب اتنسخ. لو النص مظهرش مع الصورة، اعمل لصق.");
        });
    }

    private static String requestText(float at) {
        return "دي لقطة من فيديو أبيض وأسود وعليها شبكة أرقام من 0 لـ 100 (x أفقي من الشمال، y رأسي من فوق).\n"
                + "اديني كود ألوان لتطبيقي بالصيغة دي بالظبط، في بلوك كود واحد:\n"
                + "sat=1.0 warm=0 tint=0 bright=0 con=1.0\n"
                + String.format(Locale.US, "@%.1f x,y,#RRGGBB x,y,#RRGGBB\n", at)
                + "- sat قوة اللون (0.5 لـ 2)، warm دفا (-20 لـ 20)، tint أخضر(-) أو بمبي(+) (-20 لـ 20)، "
                + "bright إضاءة (-30 لـ 30)، con تباين (0.8 لـ 1.4).\n"
                + "- من 6 لـ 15 نقطة، كل نقطة في نص حاجة واضحة (وش، لبس، سما، حيطة، زرع…) بلونها الطبيعي.\n"
                + "- سيب رقم @ زي ما هو.\n"
                + "ألوان معينة أنا عايزها: ";
    }

    private void showPreview() {
        if (!ready()) return;
        float at = seconds;
        ColorCode code = readCode();
        int[] mode = mode();
        run("بيلوّن المعاينة… (أول مرة بتاخد وقت أطول)", () -> {
            FrameColorizer colorizer = prepare(code, mode);
            Bitmap frame = Frames.load(this, input, at, 720);
            Bitmap colored = Frames.colorize(frame, colorizer);
            boolean matched = colorizer.tracker.matched();
            runOnUiThread(() -> show(colored));
            say(describe(code) + (code.pointCount() == 0 ? ""
                    : matched ? "\nاللقطة دي شبه صورة مرجعية، فنقط الألوان اتطبقت."
                    : "\nاللقطة دي مش شبه أي صورة مرجعية، فاتلوّنت تلقائي."));
        });
    }

    private void colorizeVideo() {
        if (working || !ready() || !canSave()) return;
        colorizing = true;
        ColorCode code = readCode();
        int[] mode = mode();
        result = null;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        run("بيجهّز…", () -> {
            File temp = new File(getCacheDir(), "colorized.mp4");
            try {
                FrameColorizer colorizer = prepare(code, mode);
                long began = SystemClock.elapsedRealtime();
                VideoProcessor processor = new VideoProcessor(this, input, temp, colorizer,
                        new VideoProcessor.Listener() {
                            private long shown;

                            @Override
                            public boolean cancelled() {
                                return cancel;
                            }

                            @Override
                            public void progress(float done, int[] argb, int n) {
                                long now = SystemClock.elapsedRealtime();
                                if (argb == null && now - shown < 500) return;
                                shown = now;
                                Bitmap small = argb == null ? null
                                        : Bitmap.createBitmap(argb, n, n, Bitmap.Config.ARGB_8888);
                                showProgress(done, small, now - began);
                            }
                        });
                processor.run();
                say("بيحفظ في المعرض…");
                Uri saved = Frames.save(this, "alwan_" + System.currentTimeMillis() + ".mp4", true, out -> {
                    try (InputStream in = new FileInputStream(temp)) {
                        byte[] buffer = new byte[1 << 16];
                        int read;
                        while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
                    }
                });
                runOnUiThread(() -> {
                    result = saved;
                    bar.setProgress(1000);
                });
                say("خلص ✓ الفيديو في المعرض (Movies/Alwan)."
                        + (processor.soundDropped ? "\nنوع الصوت في الفيديو الأصلي مش مدعوم فاتحفظ من غير صوت." : ""));
            } finally {
                temp.delete();
                runOnUiThread(() -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
            }
        });
    }

    private void showProgress(float done, Bitmap square, long elapsedMs) {
        String left = "";
        if (done > 0.02f) {
            long minutes = Math.round(elapsedMs * (1 - done) / done / 60000f);
            left = minutes < 1 ? " — فاضل أقل من دقيقة" : " — فاضل حوالي " + minutes + " دقيقة";
        }
        String text = String.format(Locale.US, "بيلوّن… %d%%", Math.round(done * 100)) + left
                + "\nسيب التطبيق مفتوح.";
        runOnUiThread(() -> {
            bar.setProgress((int) (done * 1000));
            status.setText(text);
            if (square != null && frameWidth > 0 && frameHeight > 0) {
                // The network works on a square; stretch it back to the shape of the video.
                picture.setImageBitmap(Bitmap.createScaledBitmap(square, frameWidth, frameHeight, true));
            }
        });
    }

    private void open(String action) {
        if (result == null) return;
        Intent intent = new Intent(action);
        if (Intent.ACTION_VIEW.equals(action)) {
            intent.setDataAndType(result, "video/mp4");
        } else {
            intent.setType("video/mp4");
            intent.putExtra(Intent.EXTRA_STREAM, result);
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(intent, "افتح بـ"));
        } catch (Exception e) {
            say("مفيش تطبيق يفتحه، هتلاقيه في المعرض.");
        }
    }

    private void paste() {
        ClipData clip = clipboard().getPrimaryClip();
        CharSequence text = clip == null || clip.getItemCount() == 0 ? null
                : clip.getItemAt(0).coerceToText(this);
        if (text == null || text.length() == 0) {
            Toast.makeText(this, "مفيش حاجة منسوخة", Toast.LENGTH_SHORT).show();
            return;
        }
        String old = codeBox.getText().toString().trim();
        codeBox.setText(old.isEmpty() ? text.toString() : old + "\n" + text);
        say(describe(readCode()));
    }

    // ---- helpers -------------------------------------------------------------------------------

    private interface Job {
        void run() throws Exception;
    }

    /** Starts a job unless one is already running. */
    private void run(String message, Job job) {
        if (!working) queue(message, job);
    }

    /** One job at a time, off the UI thread, with errors shown to the user. */
    private void queue(String message, Job job) {
        pending++;
        working = true;
        cancel = false;
        bar.setProgress(0);
        if (!message.isEmpty()) status.setText(message);
        refreshButtons();
        worker.execute(() -> {
            try {
                job.run();
            } catch (VideoProcessor.Cancelled e) {
                say("اتلغى.");
            } catch (OutOfMemoryError e) {
                say("الذاكرة مش كفاية. اقفل التطبيقات التانية وجرّب «سريع».");
            } catch (Throwable e) {
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                say("حصلت مشكلة: " + why);
            } finally {
                runOnUiThread(() -> {
                    if (--pending == 0) {
                        working = false;
                        colorizing = false;
                    }
                    refreshButtons();
                });
            }
        });
    }

    private FrameColorizer prepare(ColorCode code, int[] mode) throws Exception {
        if (model == null) model = new ColorModel(getApplicationContext());
        FrameColorizer colorizer = new FrameColorizer(model, code, mode[0], mode[1]);
        for (ColorCode.Reference r : code.references) {
            Bitmap frame = Frames.load(this, input, r.seconds, 1280);
            colorizer.addReference(Frames.squareGray(frame, mode[0]), r);
        }
        return colorizer;
    }

    private ColorCode readCode() {
        return ColorCode.parse(codeBox.getText().toString());
    }

    private static String describe(ColorCode code) {
        String text = String.format(Locale.US, "اتقرأ من الكود: %d صورة مرجعية، %d نقطة لون.",
                code.references.size(), code.pointCount());
        if (code.orphans > 0) text += "\nفيه نقط من غير سطر @الوقت قبلها، فاتجاهلت.";
        return text;
    }

    private int[] mode() {
        int index = quality.getCheckedRadioButtonId() - 100;
        return QUALITY[index >= 0 && index < QUALITY.length ? index : 1];
    }

    private void show(Bitmap frame) {
        frameWidth = frame.getWidth();
        frameHeight = frame.getHeight();
        picture.setImageBitmap(frame);
    }

    /** Android 9 and older ask for permission before an app may add files to the gallery. */
    private boolean canSave() {
        if (Build.VERSION.SDK_INT >= 29 || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        requestPermissions(new String[] {Manifest.permission.WRITE_EXTERNAL_STORAGE}, ASK_STORAGE);
        say("ادّي إذن التخزين وبعدين دوس تاني.");
        return false;
    }

    private boolean ready() {
        if (input != null) return true;
        Toast.makeText(this, "اختار فيديو الأول", Toast.LENGTH_SHORT).show();
        return false;
    }

    private void say(String text) {
        runOnUiThread(() -> status.setText(text));
    }

    private void refreshButtons() {
        for (Button b : new Button[] {pick, reference, preview, start}) b.setEnabled(!working);
        seek.setEnabled(!working);
        stop.setVisibility(colorizing ? View.VISIBLE : View.GONE);
        play.setVisibility(!working && result != null ? View.VISIBLE : View.GONE);
        share.setVisibility(!working && result != null ? View.VISIBLE : View.GONE);
    }

    private ClipboardManager clipboard() {
        return (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
    }

    private SharedPreferences settings() {
        return getSharedPreferences("alwan", Context.MODE_PRIVATE);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView label(LinearLayout parent, String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(15);
        view.setPadding(0, dp(8), 0, dp(4));
        parent.addView(view);
        return view;
    }

    private Button button(LinearLayout parent, String text, View.OnClickListener action) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(action);
        parent.addView(button, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return button;
    }
}
