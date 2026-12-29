# ألوان — تلوين الصور والفيديو الأبيض والأسود

تطبيق أندرويد يلوّن الصور والفيديو بالأبيض والأسود بموديل `richzhang/colorization`
(SIGGRAPH17) متصدّر ONNX وبيشتغل على التليفون بـONNX Runtime.

- الصور: تختار صورة → تتلوّن → تتحفظ في المعرض (Pictures/Alwan).
- الفيديو: تختار فيديو → تختار الجودة → يتلوّن ويتحفظ (Movies/Alwan).
- «كود الألوان»: تقدر تلزق كود فيه تظبيط للصورة (`sat`, `warm`, `tint`, `bright`, `con`)
  ونقط ألوان على إطارات مرجعية (`@12.4 30,42,#C68642`).

## البناء

الموديل مش محفوظ في المستودع؛ `export_model.py` بيحمّل أوزان SIGGRAPH17 ويصدّرها
`app/src/main/assets/model.onnx` (وبيختبر إن ONNX مطابق لـPyTorch).

`.github/workflows/build.yml` بيعمل ده كله على GitHub Actions وينتج `Alwan.apk` في Releases.

للتوقيع: المستودع بيقرا `ALWAN_KEYSTORE_BASE64` و`ALWAN_KEYSTORE_PASSWORD` من الـSecrets.
لو مش موجودين، الـAPK بيتوقّع بمفتاح debug مؤقت.

## الترخيص

كود الموديل والأوزان: richzhang/colorization — BSD-2-Clause.
Zhang et al., *Real-Time User-Guided Image Colorization with Learned Deep Priors*, 2017.
