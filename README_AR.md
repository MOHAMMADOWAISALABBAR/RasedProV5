# 🌌 راصد برو V5 — مشروع أندرويد أصلي (Kotlin + Camera2 RAW DNG)

مشروع أندرويد كامل جاهز للتجميع إلى ملف **APK حقيقي** مخصّص لهاتفك **Vivo V2126 (Vivo V23e — Android 14 / SDK 34 / Hardware Level FULL)** مع دعم:

- **التقاط خام حقيقي `RAW DNG` (`4080×3060`)** عبر `Camera2 API` + `DngCreator` بدون أي تكديس أو تصفية ضوضاء برمجية تلقائية (`NOISE_REDUCTION_MODE_OFF`، `EDGE_MODE_OFF`، إيقاف `OIS`/`EIS`).
- **قراءة حدود المستشعر الحقيقية تلقائياً** (`SENSOR_INFO_EXPOSURE_TIME_RANGE`، `SENSOR_INFO_SENSITIVITY_RANGE`، `LENS_INFO_MINIMUM_FOCUS_DISTANCE`) وزر **⚡ أقصى غالق** لفتح الغالق لأقصى زمن يسمح به عتاد Camera2 في هاتفك.
- **تركيز يدوي حقيقي على اللانهاية (`0.0 D`)** + **توازن لون أبيض بالكلفن (`2500K–8000K`)** باستخدام مصفوفة ألوان المستشعر المعايَرة (`ColorSpaceTransform`).
- **تصوير متتابع حقيقي ينتظر اكتمال كل تعريض طويل** قبل الانتقال للقطة التالية، مع عدّاد مباشر داخل شاشة المعاينة ووضع تعتيم الشاشة (`Blackout`) وحفظ `WakeLock`.
- **حفظ تلقائي متوافق مع Android 14 (`MediaStore`)**:
  - الصور الخام واللقطات الفردية (`DNG` / `TIFF 24-bit غير مضغوط` / `PNG` / `JPEG 100% + EXIF`): داخل **`Pictures/RasedProV5/<نوع الإطار>/`** (مثل `LIGHT`، `DARK`، `FLAT`، `BIAS`).
  - تقارير الجلسة (`CSV` و `JSON`): داخل **`Downloads/RasedProV5/Logs/`**.
- **واجهة راصد برو V5 الكاملة**:
  - الخارطة السمائية ثلاثية الأبعاد + القبلة الدقيقة + المعايرة التلقائية للبوصلة + **تصحيح الانحراف المغناطيسي تلقائياً (`GeomagneticField` → الشمال الحقيقي!)**.
  - مراقب الاهتزاز (`TYPE_LINEAR_ACCELERATION`) وقفل زاوية التصوير.
  - استضافة الواجهة محلياً عبر `WebViewAssetLoader` (سياق HTTPS آمن بدون قيود `file://`).

---

## 🚀 طريقة تجميع ملف APK مجاناً عبر GitHub Actions (خلال دقيقتين)

> **ملاحظة مهمة لمستخدمي الهاتف:** موقع GitHub لا يفك ضغط ملف `.zip` تلقائياً عند رفعه؛ يُنصح باستخدام **كمبيوتر أو أداة فك ضغط + تطبيق GitHub / Termux** لرفع المجلدات والملفات كما هي.

1. أنشئ مستودعاً (Repository) جديداً في [GitHub](https://github.com/new) (اجعله **Public** أو **Private**، كلاهما يعمل مع Actions).
2. ارفع **محتويات مجلد `RasedProV5`** مباشرة إلى جذر المستودع بحيث تكون الملفات التالية في المستوى الأول:
   - `.github/workflows/build-apk.yml`
   - `build.gradle.kts`
   - `settings.gradle.kts`
   - `gradle.properties`
   - `gradle/wrapper/gradle-wrapper.properties`
   - `app/...`
3. ادخل إلى تبويب **Actions** في المستودع:
   - سيبدأ التجميع تلقائياً بعد الرفع (أو اضغط **Build Rased Pro V5 APK** ثم **Run workflow**).
4. انتظر **~2 إلى 3 دقائق** حتى تظهر علامة الصح الخضراء ✅.
5. افتح المهمة المكتملة، ثم انزل إلى قسم **Artifacts** واضغط على:
   - **`RasedProV5-VivoV23e-APK`**
6. فك الضغط عن الملف المحمّل لتحصل على **`app-debug.apk`** وثبّته على هاتفك **Vivo V23e**!

> إذا كنت تستخدم **Android Studio** على الكمبيوتر: افتح مجلد `RasedProV5` مباشرة ثم اختر **Build → Build Bundle(s) / APK(s) → Build APK(s)**.

---

## 📝 ملاحظة فنية حول عدسات Vivo V2126 (V23e)

- من تقرير الفحص الذي أرسلته:
  - **الكاميرا الخلفية `ID 0`**: تدعم `FULL` + `MANUAL_SENSOR` + `MANUAL_POST_PROCESSING` + `RAW` بدقة `4080×3060` (ممتازة جداً للتصوير الفلكي و`DNG`).
  - **الكاميرا الأمامية `ID 1`**: لا تتضمن `RAW` ضمن قائمة `availableCapability`، لذلك سيعرض التطبيق لها حفظ `TIFF / PNG / JPEG` تلقائياً ويفعّل `RAW DNG` على `ID 0`.
- إن فرضت واجهة **Vivo HAL** في Android 14 حداً أقصى لـ `SENSOR_EXPOSURE_TIME` داخل Camera2 أقل من وضع Pro الرسمي (مثلاً 16 ثانية أو 32 ثانية)، فسيعرض التطبيق **القيمة الفعلية الحقيقية** المقروءة من مستشعر هاتفك فور فتح الكاميرا، ويسجل الزمن الفعلي المقرؤ من `TotalCaptureResult` في سجل CSV/JSON وفي بيانات DNG.
- لميزة التكديس (Stacking): التطبيق يحفظ كل لقطة فردية خام بدون دمج أو تصفية لتكديسها لاحقاً في **Siril** أو **DeepSkyStacker** أو **Sequator**.
