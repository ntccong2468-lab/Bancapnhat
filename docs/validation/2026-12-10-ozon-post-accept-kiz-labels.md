# Gán KIZ sau khi nhận đơn và xuất PDF Ozon FBS

Mã nguồn dựa trên Java `v1.6.14`, commit `33d178f4f85ca110ccacd098ca2c0f41531bbcdc`. Bản sửa nằm trên `fix/ozon-post-accept-kiz-labels`. [Mốc phát hành trên GitHub](https://github.com/ntccong2468-lab/Bancapnhat/releases/tag/v1.6.14).

## Luồng Ozon FBS

- Khi nhận đơn, Ozon vẫn quyết định đơn có thể chuyển sang chờ giao. VN Code xử lý yêu cầu KIZ bắt buộc trước khi nhận và để KIZ tùy chọn cho thao tác riêng. Các yêu cầu gửi dở vẫn dùng biên nhận để đối soát.
- Trong giao diện tiếng Việt, mở menu chuột phải của đơn tại **Đơn mới**, hoặc tại **Đang giao hàng** nếu đơn đã in và vẫn chờ bàn giao, rồi chọn **Gán KIZ cho đơn đã nhận**. Thao tác dùng nguồn kho đã chọn. Ứng dụng đọc lại trạng thái và so mã với từng exemplar đã gửi. Nếu Ozon bỏ cờ có thể thêm KIZ sau khi nhận mã, lần thử lại đối soát dữ liệu đã lưu.
- Đơn thường xuất trang vận chuyển gốc của Ozon. Đơn bắt buộc có nhãn kết hợp barcode sản phẩm và Data Matrix KIZ bên cạnh trang vận chuyển. Lô báo riêng đơn thiếu KIZ hoặc đơn có trang vận chuyển chưa xác định được danh tính để ghép. Tệp danh sách lấy hàng đi theo các đơn đã xuất. Biên nhận in lại cũ vẫn dùng thông tin đã đối soát.
- Kiểm tra liên kết GTIN và tồn kho phục vụ nhận đơn hoặc in nhãn chỉ xét các sản phẩm cần KIZ bắt buộc.
- Nếu một đơn có KIZ từ trước mà ứng dụng chưa đối soát được từng mã, thao tác báo cần đối soát trước khi sửa mã hiện có.

## Kiểm thử

Maven trên Temurin 25.0.5.1 và JavaFX/Linux với Xvfb chạy đạt 225 ca thuộc 14 lớp Ozon. Lượt đầu gặp timeout lúc hai tác vụ của ca mô phỏng nhấp đúp chờ nhau. Sau khi dùng hai luồng riêng, ca này xác nhận hai lần đọc và một mã được giữ.

Lượt cuối đạt 26 ca gán và đối soát KIZ, có ca bổ sung cho trạng thái đang kiểm tra sau khi nhận đơn. Ca này xác nhận lần thử lại đọc được mã đã qua kiểm tra ngay cả khi Ozon bỏ cờ có thể thêm KIZ và cờ cho phép đóng gói. Mock ghi nhận một lần gửi mã và một lần nhận đơn.

Lô PDF hỗn hợp đối chiếu nội dung trang vận chuyển gốc, đọc barcode sản phẩm và Data Matrix bằng trình giải mã, và kiểm tra loại đúng trang của đơn thiếu KIZ. Ca 100 đơn đọc mã ở 203 và 300 DPI. Ca 1.000 đơn tải nhãn qua 10 tác vụ lô.

Các ca sử dụng SQLite thử, Ozon giả lập và PDF tổng hợp. Chưa nghiệm thu bằng tài khoản seller hoặc trên Windows. Bản sửa chưa được phát hành.
