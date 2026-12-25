# Hướng dẫn build APK qua GitHub Actions (chạy hoàn toàn trên điện thoại)

## 1. Tạo repo GitHub và đẩy thư mục `android_app` lên
1. Đăng nhập GitHub trên điện thoại hoặc máy tính → tạo một repository mới (ví dụ `autopass-android`, để **Private** hay **Public** đều được).
2. Mở thư mục `c:\Users\monon\Desktop\autumatic\android_app` trên máy tính (hoặc Termux) và push toàn bộ nội dung bên trong `android_app` lên nhánh `main`:
   ```bash
   cd android_app
   git init
   git add .
   git commit -m "Initial Android WebView app"
   git branch -M main
   git remote add origin https://github.com/<TEN_GITHUB_CUA_BAN>/autopass-android.git
   git push -u origin main
   ```
   *(Lưu ý: thư mục `.github/workflows/build-apk.yml` phải nằm ở gốc của repo GitHub thì Actions mới tự chạy).*

## 2. Tải file `.apk` từ GitHub Actions
1. Vào repo vừa tạo trên GitHub → bấm tab **Actions**.
2. Chọn workflow **Build Android APK** đang chạy (hoặc đã xong dấu tích xanh).
3. Đợi ~2–3 phút cho đến khi hiện dấu tích xanh **Success**.
4. Kéo xuống mục **Artifacts** ở cuối trang → bấm tải **`AutoPassAndroid-debug-apk`** (file `.zip`), giải nén ra được **`app-debug.apk`**.
5. Cài **`app-debug.apk`** lên điện thoại Android.

## 3. Cách sử dụng App trên điện thoại
1. Mở app **AutoPass Android**.
2. Nếu chưa có URI đã lưu, app hỏi `MONGODB_URI` một lần ở lần mở đầu tiên. Dán URI (hỗ trợ cả `mongodb+srv://...`) rồi bấm **Lưu**; URI được lưu trên thiết bị. Nếu bỏ qua, app không tự hỏi lại; bấm nút **MongoDB** để cấu hình thủ công.
3. Chọn chế độ (`Tất cả`, `Chỉ UnlockTool`, hoặc `Chỉ TSM`) → bấm **Bắt đầu**.
4. App tự lấy tài khoản `waiting` từ MongoDB (`thuetooll.accounts`), khóa sang `updating`, mở trang đăng nhập trong `WebView`, chờ 5 giây rồi điền sẵn `username`/`password`.
5. Bạn tích xác minh (nếu có) và bấm **Login** trực tiếp trên màn hình; app sẽ tự chuyển sang trang đổi mật khẩu, điền mật khẩu mới dạng `Tulxxxxxxx`, bấm lưu và tự động cập nhật `password` + `status = "available"` lên MongoDB.
   * Có sẵn các nút **Điền Form**, **Đã xong & Lưu**, **Lỗi / Bỏ qua** để bạn can thiệp thủ công bất cứ lúc nào nếu trang web đổi giao diện.
