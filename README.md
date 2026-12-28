# شنوا — اپلیکیشن اندروید (Shenava Android)

پروژهٔ اندروید شنوا (WebView + موتور بومی تبدیل گفتار به متن روی گوشی).

## بیلد در GitHub Actions

با هر push روی برنچ `main` (یا از بخش Actions → Run workflow) بیلد خودکار اجرا می‌شود و APK در همان اجرا به‌صورت artifact با نام `shenava-unsigned-apk` قابل دانلود است.

## امضا (Signing)

بیلد CI عمداً **بدون امضا (unsigned)** است. فایل `keystore` و رمزش هرگز وارد این ریپو نمی‌شوند و فقط در workspace نگهدارنده ذخیره می‌شوند. APK خروجی پس از دانلود، با همان keystore امضا و سپس روی گوشی نصب/آپدیت می‌شود.

## بیلد محلی

```bash
./gradlew :app:assembleRelease
```

خروجی: `app/build/outputs/apk/release/app-release-unsigned.apk`
