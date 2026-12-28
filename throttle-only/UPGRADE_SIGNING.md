# إصدار تحديث محبس الداتا 2.3

هذا المسار يبني تحديثًا للتطبيق القديم، وليس تطبيقًا مستقلًا جديدًا.

## هوية التطبيق

- Application ID: `com.hamza.kemet.throttle`
- Version name: `2.3`
- Version code: `23`
- APK output: `throttle-only/downloads/mahbas-eldata-v2.3.apk`

يجب الحفاظ على معرّف التطبيق ومفتاح التوقيع الأصليين. تغيير مفتاح التوقيع يمنع Android من تثبيت الملف كتحديث فوق النسخة القديمة.

## أسرار GitHub المطلوبة

أضف القيم التالية من إعدادات المستودع: **Settings → Secrets and variables → Actions**.

| Secret | المطلوب |
|---|---|
| `LEGACY_RELEASE_KEYSTORE_BASE64` | ملف keystore القديم بعد تحويله إلى Base64 |
| `LEGACY_RELEASE_KEY_ALIAS` | alias المفتاح القديم |
| `LEGACY_RELEASE_KEYSTORE_PASSWORD` | كلمة مرور keystore |
| `LEGACY_RELEASE_KEY_PASSWORD` | كلمة مرور المفتاح الخاص؛ يمكن تركها مساوية لكلمة مرور keystore |
| `LEGACY_EXPECTED_CERT_SHA256` | بصمة شهادة توقيع النسخة القديمة SHA-256 |

لا ترسل ملف keystore أو قيم Base64 أو كلمات المرور داخل المحادثات، ولا تضعها في ملفات المشروع أو commits.

## استخراج بصمة النسخة المثبتة/القديمة

باستخدام Android Build Tools:

```bash
apksigner verify --print-certs mahbas-eldata-v2.2.apk
```

خذ قيمة `Signer #1 certificate SHA-256 digest` وضعها في `LEGACY_EXPECTED_CERT_SHA256`. يقارن سكربت البناء البصمة الفعلية بالبصمة المتوقعة، ويرفض الإصدار عند عدم التطابق.

## ترميز ملف keystore

Linux/macOS:

```bash
base64 -w 0 legacy-release.keystore
```

PowerShell:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes(".\\legacy-release.keystore"))
```

انسخ الناتج مباشرة إلى GitHub Secret، وليس إلى الدردشة.

## ملفات CI التجريبية

إذا لم تتوفر أسرار التوقيع القديم، ينشئ GitHub Actions مفتاحًا مؤقتًا للاختبار ويرفع artifact باسم:

`mahbas-eldata-v2.3-ci-test-apk`

هذا الملف مخصص للتحقق من البناء والاختبارات فقط، ولا يصلح كتحديث للنسخة القديمة ولا ينبغي توزيعه للمستخدمين.

عند توفر جميع الأسرار الصحيحة واجتياز فحص البصمة، يمكن للبناء إصدار ملف تحديث موقّع بالمفتاح القديم.
