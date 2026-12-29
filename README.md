# ألوان — تلوين الفيديو الأبيض والأسود

تطبيق أندرويد (عربي RTL) بيلوّن الفيديو الغير ملوّن بموديل `richzhang/colorization`
(SIGGRAPH17) متصدّر ONNX، وشغال على التليفون بـONNX Runtime من غير إنترنت.

## إزاي بيشتغل

1. «اختار فيديو» → `ACTION_OPEN_DOCUMENT` (مش محتاج صلاحية).
2. بتختار لحظة من الشريط، و«معاينة اللحظة دي بالألوان» بيعرض شكلها قبل التلوين الكامل.
3. «لوّن الفيديو كله» → فك ترميز H.264 frame by frame، تلوين، إعادة ترميز، والصوت بيتنقل
   زي ما هو. الناتج في `Movies/Alwan`.
4. «صورة مرجعية» بتطلع لقطة بعرض ١٢٨٠ عليها شبكة أرقام، تبعتها لـClaude، وترجع تلزق
   «كود الألوان» في الخانة.

## كود الألوان

```
sat=1.2 warm=3 tint=0 bright=0 con=1.1
@12.4 30,42,#C68642 70,10,#6CA6D9
```

السطر الأول لكل الفيديو، وكل `@ثانية` بتبدأ صورة مرجعية بعدها نقط `x,y,#RRGGBB`
بالنسبة المئوية من الصورة. أي كلام تاني بيتجاهل، فممكن تلزق رد شات كامل زي ما هو
(`ColorCode.parse` بيتعامل مع الأرقام العربية وعلامات الاتجاه).

## الكود

| ملف | دوره |
| --- | --- |
| `MainActivity.java` | الشاشة كلها وترتيب الخطوات |
| `ColorModel.java` | تحميل `assets/model.onnx` وتشغيل ONNX Runtime |
| `FrameColorizer.java` | الموديل بيشتغل على إطارات مفتاحية والتلوين بينها |
| `VideoProcessor.java` | فك/ترميز الفيديو والصوت بـMediaCodec وMediaMuxer |
| `HintTracker.java` | مطابقة اللقطة بالصورة المرجعية وتحويل النقط لإحداثيات |
| `ColorMath.java` | تحويلات Lab / YUV وبناء جدول الإضاءة |
| `Frames.java` | لقطات من الفيديو والحفظ في المعرض |
| `ColorCode.java` | قراءة كود الألوان |

الجودات: سريع (مقاس الموديل ١٧٦، إطار مفتاح كل ٨)، متوازن (٢٥٦/٦)، أجود (٢٥٦/٢).

## البناء

الموديل مش في المستودع؛ `export_model.py` بيحمّل أوزان SIGGRAPH17 من
richzhang/colorization ويصدّر `app/src/main/assets/model.onnx` (نسخة float16، حوالي ٦٨ ميجا)،
وبيختبر إن ONNX مطابق لـPyTorch على مقاس ١٧٦ و٢٥٦ قبل ما يخلص.

`.github/workflows/build.yml` بيعمل ده كله على GitHub Actions وينتج `Alwan.apk` في Releases.

التوقيع: الـworkflow بيقرا `ALWAN_KEYSTORE_BASE64` و`ALWAN_KEYSTORE_PASSWORD` من Secrets
ويوقّع بمفتاح release ثابت (CN=Alwan) عشان كل نسخة جديدة تتركب فوق اللي قبلها. من غير
الـsecrets بيوقّع بمفتاح debug مؤقت، والنسخ بعدها مش هتتركب فوق بعضها.

## الترخيص

كود الموديل والأوزان: richzhang/colorization — BSD-2-Clause.
Zhang et al., *Real-Time User-Guided Image Colorization with Learned Deep Priors*, 2017.
