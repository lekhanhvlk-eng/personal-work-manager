# ProofCam

Camera chụp ảnh làm bằng chứng: mở lên là chụp, ảnh tự in **giờ · ngày · thứ · địa chỉ · tọa độ**. Không quảng cáo, không cần tài khoản.

- Ảnh lưu vào `DCIM/ProofCam` (Thư viện Samsung → Album → ProofCam), có GPS và giờ trong EXIF.
- Khung ngắm hiện đúng dấu sẽ in lên ảnh.
- Nút âm lượng = nút chụp. Chạm để lấy nét, chụm 2 ngón để zoom.
- Mất mạng: vẫn in tọa độ; có mạng mới in tên đường.
- Cảnh báo đỏ nếu giờ máy đang chỉnh tay (tắt "Ngày giờ tự động").
- Android 10 trở lên.

## Build

```bash
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew :app:assembleRelease          # app/build/outputs/apk/release/app-release.apk
./gradlew :app:testDebugUnitTest        # ảnh mẫu dấu: app/build/stamp-preview/*.png
```

Ký bản release: tạo `keystore.properties` (storeFile, storePassword, keyAlias, keyPassword) cạnh
`settings.gradle.kts`. File này và keystore bị git-ignore, **không commit** (repo đang public).
Không có thì APK được ký bằng debug key của máy build.
