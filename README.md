<div align="center">

<img src="app/src/main/res/drawable-nodpi/duckchess_logo.png" alt="duckchess logo" width="96" />

# duckchess — Android Live Analyzer (`v2.3`)

**Trợ lý phân tích cờ vua trực tiếp theo thời gian thực trên mọi máy Android & giả lập (BlueStacks / LDPlayer)**

![Platform](https://img.shields.io/badge/Platform-Android%207.0--15%2B-3DDC84?style=flat-square&logo=android&logoColor=white)
![Language](https://img.shields.io/badge/Kotlin-1.9%2B-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![Engine](https://img.shields.io/badge/Engine-Stockfish%20WASM%20Universal-black?style=flat-square)
![Release](https://img.shields.io/badge/Version-v2.3-D9FF61?style=flat-square)

</div>

> [!NOTE]
> **Phạm vi sử dụng:** Học tập, phân tích thế cờ, luyện khai cuộc và rèn tư duy chiến thuật. Không sử dụng để gian lận trong các ván đấu trực tuyến có xếp hạng.
> - Phiên bản dành cho **Windows PC**: [duckconvitt/duckchess](https://github.com/duckconvitt/duckchess)

---

## Tải về & Cài đặt nhanh (`duckchess-live.apk`)

1. Tải trực tiếp file **[`duckchess-live.apk` (Bản mới nhất `v2.3`)](https://github.com/duckconvitt/duckchess-android/releases/latest/download/duckchess-live.apk)** hoặc xem đầy đủ tại mục **[Releases](https://github.com/duckconvitt/duckchess-android/releases)**.
2. Cài đặt lên mọi điện thoại Android (Android 7.0 – Android 15+, gói Universal siêu nhẹ `~3.9 MB` tương thích mọi kiến trúc chip `arm64`, `armv7`, `x86_64`) hoặc kéo thả trực tiếp file `.apk` vào giả lập **BlueStacks / LDPlayer**.
3. **2 Chế độ hoạt động linh hoạt (`v2.3`)**:
   - **🌐 Chơi Ngay Trong App (Chess.com / Lichess — Khuyên dùng)**: Mở bàn cờ Web trực tiếp ngay bên trong **duckchess** (bảo mật 100% HTTPS, cô lập Cookie, tự ngắt quét màn hình ở trang đăng nhập) — **không cần cấp quyền quay màn hình**, **không bị màn hình đen (`FLAG_SECURE`)** như khi dùng app Chess.com cài ngoài!
   - **▶ Khung Nổi Ngoài App**: Dùng đè lên trình duyệt **Chrome** hoặc các ứng dụng cờ không chặn quay màn hình; bản `v2.3` đã mở khóa hoàn toàn cảm ứng xuyên thấu trên **Android 12 / 13 / 14 / 15+**.
4. **Mẹo để nhận diện mượt 100%**: Ưu tiên để **bàn cờ & quân cờ mặc định** và đóng gọn bảng cài đặt `⚙` để không che bàn cờ.

---

## Điểm mới & Tính năng nổi bật (`v2.3`)

| Nhóm tính năng | Chi tiết |
| :--- | :--- |
| **1. Mở Khóa Khung Nổi Android 12–15 & Web Cờ Bảo Mật (`v2.3`)** | • Tương thích chuẩn `Untrusted Touch Occlusion` trên Android 12–15+ giúp chạm/kéo quân trên Chrome mượt 100% khi bật Khung nổi.<br>• Chế độ **🌐 Chơi Ngay Trong App** khóa cứng `HTTPS`, chặn trích xuất backup Cookie (`allowBackup="false"`), tắt lưu form/mật khẩu, tự ngắt quét pixel khi ở trang `/login` và có nút **Xoá phiên đăng nhập** 1 chạm.<br>• Tự động báo banner **`🔔 Đã có bản mới`** ngay trong app mỗi khi có bản phát hành mới trên GitHub. |
| **2. 100% Tự động — Chuẩn Cả Bên Đen & Tàn Cuộc** | • Tự động định vị bàn cờ 8×8 trên màn hình dọc, tự bám lại khi cuộn trang web và chuẩn hoá nhận diện chiều quân **Đen / Trắng** ngay cả khi đồng bộ giữa ván.<br>• Khử nhiễu vương miện Vua & viền đỏ chiếu tướng ở tàn cuộc ít quân khi 2 Vua áp sát nhau. |
| **3. Sửa Triệt Để Lichess & Hiển Thị Quân Phong Cấp** | • Nhận diện chuẩn highlight xanh ô-liu & nhập thành trên **Lichess Android**, triệt tiêu lỗi kẹt *"Chờ đối thủ"* sau nước ăn quân.<br>• Hiển thị rõ huy hiệu quân Phong cấp (**`=Q`, `=N`, `=R`, `=B` — Phong Hậu/Mã/Xe/Tượng**) ngay đầu mũi tên và trên thanh nổi. |
| **4. Tối Ưu Máy Yếu & Chuẩn Hoá Thanh ELO** | • Tái sử dụng bộ đệm ảnh `0-allocation` + **LRU Cache 64 thế cờ** giảm tải tối đa RAM/CPU cho máy cấu hình thấp.<br>• Chuẩn hoá thanh kéo **Realtime ELO** (`1320 → Tối đa`) trên động cơ Stockfish WASM. |
| **5. Thanh nổi gọn nhẹ & 45+ Khai cuộc (`⚙`)** | • Hiển thị **Mũi tên gợi ý** (`!!` Thiên tài, `★` Tốt nhất, `✓` Khá, Premove) và thanh **Adaptive Eval Bar**.<br>• Tích hợp **45+ Khai cuộc Trắng / Đen** (gồm **Alien Gambit** bắt buộc thí Mã 1 mũi tên, **London System**, **Dog Gambit**, **Bongcloud**, **Stafford**...).<br>• Bấm **`−`** để thu gọn hoàn toàn về huy hiệu **logo `duckchess` nổi**. |

---

## Tự build từ mã nguồn

Yêu cầu: **JDK 17–21** và **Android SDK (`compileSdk 35`)**.

```bash
# Chạy toàn bộ 29 bộ kiểm thử JUnit (Vision, Lichess, Endgame, Black Sync, Promotion & Alien Gambit)
./gradlew testDebugUnitTest

# Đóng gói APK Release Universal (~3.9 MB, tương thích mọi dòng máy Android 7.0 – 15+)
./gradlew assembleRelease
```
