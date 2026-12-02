# Smart Camera (Kotlin / Camera2 / OpenGL ES 3)

Mở thư mục này bằng **Android Studio (Koala+)** → Sync → *Build > Build APK(s)*.
Hoặc `gradle wrapper --gradle-version 8.7` rồi `./gradlew assembleRelease` (APK ký debug để cài ngay).
minSdk 29, targetSdk 34. Project chưa được biên dịch thử trong môi trường tạo ra nó (không có Android SDK) —
nếu Gradle báo lỗi biên dịch nhỏ, gửi log để sửa.

## Tính năng đã làm
| Yêu cầu | Cách làm | File |
|---|---|---|
| Chống rung Shi-Tomasi realtime | Shi-Tomasi + Lucas-Kanade tháp 3 tầng + RANSAC, quỹ đạo lọc IIR không trễ, bù bằng shader. OIS phần cứng bật kèm. | `stab/ShiTomasiStabilizer.kt` |
| Khoá ngang/dọc bằng gia tốc | Gia tốc kế + con quay (bộ lọc bù). 3 chế độ: tắt (snap 90°), ±15°, **360°** | `sensor/HorizonLock.kt`, `util/Geo.kt` |
| Zoom vừa khít, xoay 360° không lộ đen | `Geo.fitK360`: zoom cố định = đường chéo/cạnh ngắn (4:3 → ~1.67x, nhân thêm 1/0.94 nếu bật chống rung). Chế độ ±15° dùng zoom động tối thiểu. | `util/Geo.kt` |
| Phơi sáng > 1 phút, không crash | Chồng nhiều khung thủ công (≤30s/khung, theo giới hạn phần cứng); bộ cộng dồn là **file mmap** nên không OOM; thử lại + mở lại camera nếu HAL chết; wake lock; dừng sớm vẫn ghép phần đã có. 3 kiểu ghép: Cộng sáng / Trung bình / Vệt sáng. Tối đa 240 khung (30 phút ở 30s/khung). | `night/LongExposure.kt`, `SmartCamera.takeNight` |
| HEVC 3:4 / 4:3 full cảm biến | Chọn size 4:3 lớn nhất mà camera + encoder HEVC của máy xác nhận (`areSizeAndRateSupported`), MediaRecorder HEVC + AAC. Bitrate theo số pixel. | `video/VideoSizePicker.kt` |
| Chuyển camera mượt | Đóng băng khung cuối → làm mờ (mipmap) → cross-fade 350ms khi camera mới ra khung đầu. Encoder vẫn nhận khung nên đổi camera được cả khi đang quay. | `gl/GlPipeline.kt` |
| Giả lập log (ảnh + video) | Generic Log, S-Log3, ARRI LogC. Shader (video) và LUT 8-bit (ảnh) dùng cùng công thức. | `color/LogCurves.kt`, `gl/Shaders.kt` |
| Lọc sương mù | Ảnh: model TFLite nếu có, nếu không dùng Dark Channel Prior + Guided Filter. Video: xấp xỉ DCP trong shader. | `dehaze/Dehazer.kt` |

## Cần biết (trung thực)
1. **Model dehaze chưa kèm theo.** Mình không có mạng để tải trọng số. Đặt file `dehaze.tflite`
   (AOD-Net hoặc model NHWC float, vào/ra 0..1) vào `app/src/main/assets/` là tự dùng; không có thì chạy DCP cổ điển.
   Video realtime luôn dùng bản shader xấp xỉ (có thể thấy viền halo ở cạnh tương phản mạnh).
2. **Full cảm biến phụ thuộc máy.** Nhiều máy chỉ cho SurfaceTexture 4:3 ≤ 4000x3000 hoặc encoder HEVC giới hạn; app tự lùi xuống size lớn nhất hợp lệ.
   Luồng video lớn + luồng phân tích nhỏ có thể bị HAL từ chối trên máy LIMITED → app tự tắt chống rung Shi-Tomasi và báo trên màn hình.
3. **Phơi sáng "hơn 1 phút" = ghép khung**, không phải một khung dài (phần cứng giới hạn ~30s). Hãy đặt máy cố định (chân máy). Không bù xoay sao.
4. **Dấu góc khoá ngang** được suy ra bằng toán; nếu máy bạn bị ngược chiều, bật "Đảo chiều" trong Tuỳ chỉnh.
5. Khi khoá ngang bật, bộ chống rung chỉ bù tịnh tiến (phần xoay do gia tốc/con quay lo, tránh bù chồng).
6. Ảnh/video camera trước lưu theo hướng gương như preview.
7. Hướng đầu ra: để dùng trọn khung cảm biến, cầm máy dọc cho 3:4 và ngang cho 4:3 (khoá ngang tắt thì khung snap theo 90°).
8. Ảnh chụp thường là 1 khung JPEG + khoá ngang + log + khử sương; chưa có HDR đa khung.
9. Ảnh lưu `Pictures/SmartCamera`, video `Movies/SmartCamera`.

## Tinh chỉnh nhanh
- Độ mượt chống rung: `alpha` trong `ShiTomasiStabilizer` (0.93 ≈ 0.5s; tăng = mượt hơn, trễ hơn).
- Lề bù rung: `0.94` trong `GlPipeline.sceneParams` và `0.03` trong `ShiTomasiStabilizer.publish`.
- Giới hạn phơi sáng mỗi khung đêm: `30_000_000_000L` trong `SmartCamera.takeNight`.
