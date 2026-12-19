# Kiểm chứng Bank Module SDK và Workflow Engine

**Quyết định ngày 19/12/2026.** Tiếp tục thử nghiệm trên dữ liệu giả lập. Chưa mở lưu lượng thật. Không có ngân hàng nào đã nghiệm thu. Phạm vi gồm một hàm phân loại thẻ, một nguồn quan sát và một quy trình duyệt kích hoạt rule. Xem [cách chạy và cách dừng](extension-lab.md).

## Phạm vi thử nghiệm

- So sánh với mốc `ad7d5c6`. Hai nhóm có 12 ticket mỗi nhóm. Phiên bản dịch vụ và bằng chứng chạy được ghi ở bảng kết quả.
- BEP nhúng dùng Chrome, Playwright, hai phiên nhân viên, IAM và trang chứa giả lập. Admin BFF, Earning, Core, Kafka và PostgreSQL là dịch vụ thật trong môi trường kiểm thử.
- Engine Rochallor `f4f19de` chạy bản Linux ARM64 qua REST. Định nghĩa `loyalty-rule` v1 và v2 dùng WAIT. V3 thêm timer ngắt. BPM thay thế được mô phỏng trong bộ nhớ. Chưa thử gRPC, worker, mất lease, USER_TASK, BPM của ngân hàng thật hay xác thực mTLS ngoài lab.
- SDK 0.1.0 được đóng gói, giải nén và dựng mẫu từ môi trường sạch. Đã thử luồng kỹ thuật tự phục vụ. Chưa có đội kỹ thuật ngân hàng độc lập xác nhận tài liệu và gói.
- Mỗi hồ sơ dùng dữ liệu giao dịch giả lập riêng theo tiền tệ. Mỗi lần đo gửi đồng thời sáu đề nghị. Với cỡ mẫu này, p95 theo thứ hạng gần nhất bằng số đo lớn nhất. Phép đo phục vụ kiểm tra hồi quy, chưa xác định công suất hoặc chi phí dịch vụ thực tế.

Các bài `extension_cases.py` chạy theo thứ tự trong một dự án Docker riêng cho mỗi hồ sơ. OFF và OBSERVE dùng cùng mẫu giao dịch và điều kiện nghiệp vụ. OBSERVE kế tiếp rule đã kích hoạt ở OFF, dùng mã mới và kiểm tra phần tăng của số dư. A kiểm tra một Program. B và C bổ sung chuyển Program, kiểm tra phản hồi đến chậm và từ chối lưu nháp ngoài quyền.

## Kết quả đo

Tổng cộng 72 đề nghị trong 12 lượt đo. Mỗi lượt dùng sáu hồ sơ cùng lúc. Ngưỡng gửi p95 dưới 5.000 ms, nhận điểm trong 20.000 ms và đối chiếu trong 30.000 ms. Chế độ OFF là mốc so sánh. Ở các chế độ còn lại, thử tích điểm khi đã ngắt kết nối bên điều phối. Thời gian đối chiếu tính từ khi khôi phục kết nối đến khi xử lý xong cả sáu quyết định. Cả 12 lượt đều không có chênh lệch đối soát.

| Hồ sơ | Chế độ | Điều phối | Gửi p95 (ms) | Nhận điểm (ms) | Đối chiếu xong (ms) |
|---|---|---|---:|---:|---:|
| A | OFF | — | 144 | 1103 | 288 |
| A | OBSERVE | Rochallor | 89 | 1052 | 1309 |
| A | COORDINATE | Rochallor | 84 | 1036 | 1322 |
| A | COORDINATE | BPM mô phỏng | 118 | 1066 | 1370 |
| B | OFF | — | 92 | 1049 | 224 |
| B | OBSERVE | Rochallor | 82 | 1059 | 1317 |
| B | COORDINATE | Rochallor | 138 | 1054 | 1414 |
| B | COORDINATE | BPM mô phỏng | 95 | 1085 | 1343 |
| C | OFF | — | 393 | 1281 | 1052 |
| C | OBSERVE | Rochallor | 122 | 1059 | 1317 |
| C | COORDINATE | Rochallor | 126 | 1079 | 1353 |
| C | COORDINATE | BPM mô phỏng | 88 | 1066 | 1406 |

Ngưỡng thực thi module là 500 ms và 10.000 fuel. Cột thời gian chạy lại ghi một lần phân loại thành công sau sự cố. WF-T10 đo thời gian từ khi bỏ lỗi kết nối đến lúc tìm lại được quy trình và đối chiếu quyết định trong lần khởi động lại Core.

| Hồ sơ | Program | Gửi BEP OFF / OBSERVE (ms) | Khôi phục WF-T10 (ms) | Chạy lại module (ms) | Fuel đã dùng | Giữ tra soát |
|---|---:|---:|---:|---:|---:|---:|
| A | 1 | 183 / 69 | 3054 | 17 | 6 | 1 |
| B | 3 | 152 / 69 | 2044 | 1 | 6 | 1 |
| C | 2 | 639 / 244 | 3085 | 1 | 6 | 1 |

## Hồi quy trên cùng bản dịch vụ

| Bộ kiểm tra | Kết quả |
|---|---|
| Java | 369 đạt trên bảy dịch vụ. Core 115, Earning 94, Admin BFF 16, Mobile BFF 12, Redemption 70, Campaign 37, Integration Bridge 25. |
| Bộ công cụ | 13 kiểm tra hợp đồng, 15 kiểm tra triển khai và 7 kiểm tra simulator đều đạt. |
| Bank Integration SDK 1.0.0 | 68 đạt, 16 bỏ qua theo khả năng khai báo. A 27/28, B 20/28, C 21/28. |
| Bank Module SDK 0.1.0 | 3 bài kiểm thử đạt. Đã dựng gói và kiểm tra hai mẫu từ môi trường Python 3.12 mới. Digest mẫu khớp gói đã dùng trên BEP của B. |
| E2E mở rộng | 108 đạt, 36 trên mỗi hồ sơ. Chrome bắt buộc, không có ca bị bỏ qua trong bộ này. WF-T08 nằm ngoài bộ chạy. |
| E2E mặc định | 60 đạt. Đối soát hai lần trùng khớp, không có chênh lệch. |
| Khôi phục | Sao lưu 0,437 giây. Khôi phục và đối chiếu 3,327 giây. Đã thử bốn cơ sở dữ liệu, loại trừ ShedLock, Kafka offsets và chuyển dịch vụ đang chạy. |
| Hồ sơ và adapter | 6 đạt, dùng cùng bảy image. |
| Đa chương trình | 12 đạt trên A, B, C. Giao dịch trước lúc tham gia, dù gửi sau đó, nhận 0 điểm. |
| Phân quyền, IAM, BEP | 15 đạt trên A, B, C. Cả ba hồ sơ đã chạy Chrome. |
| Diễn tập tải B | 1 đạt. Hai worker, 212 sự kiện, 318 khoản cấp trên P1 và P2. Không lệch đối soát. |

Bộ mặc định chủ động tạo cảnh báo giữ chỗ quá hạn, cashback cần tra soát, voucher đến trễ và quyết định bị chặn. Bộ đối soát không báo lệch sổ.

Sáu báo cáo hành trình và phân quyền đã qua đối soát trước khi tạo manifest trong lab. Bộ mở rộng có báo cáo riêng. Khi chạy song song, lần khởi động đầu của bộ phân quyền C trùng cổng với bộ mở rộng C. Đã dừng môi trường tạm và chạy lại trọn bộ phân quyền sau khi cổng được giải phóng.

Bài tải B dùng 100 sự kiện ở mức gửi 100/s rồi 100 sự kiện ở 500/s với một worker bị dừng giữa đợt. Độ trễ p95 lần lượt là 3,622 và 3,898 giây. Đợt khởi động lại Kafka có 10 sự kiện đã xác nhận, p95 là 17,669 giây. Đây là bài riêng với hai khách hàng, hai worker và bộ dữ liệu khác. Có thể dùng làm mốc kiểm tra hồi quy. Chưa đo tải 500/s trên đường gọi module hoặc quy trình duyệt.

Đã đối chiếu 11 tệp trong manifest và 85 tệp migration, hợp đồng và schema với mã băm đã ghi. Đã xác minh 53 migration có phiên bản và danh mục 62 bảng ứng dụng, gồm khóa chính và thứ tự các cột. Đã kiểm tra tám hợp đồng OpenAPI và khớp 139 thao tác của bảy dịch vụ với danh mục API. Năm thao tác của adapter có hợp đồng riêng.

### Định danh bản kiểm thử

- Mã dịch vụ `543bd4ae4415ee11be091499966a46da703c63a7`. Các commit `593e542` và `1a708db` bổ sung kiểm thử Java, không sửa mã chạy.
- SHA-256 của Rochallor Engine `69eec7a77beb7e2aa966f1c3e6c884098527353ef784a99e44c33da0adfeeeab`.
- SHA-256 của Bank Module SDK 0.1.0 `017d3d6997539ab50d3624c08df9ddf00e271c6c8875fa729a5801b2097a83bc`.

| Image | SHA-256 |
|---|---|
| loyalty-admin-bff | `3adefe00ec11426192a5a24423747f544940627a0bad6ef668ae61730d51b8a9` |
| loyalty-campaign | `6a06872c30c19eba16954c352002b22f7d0746a5afd6ea3781bdf6fc095004ea` |
| loyalty-core | `336eb7be6b316331294e97a8acee337fa87ca56a80ff5d6a0dd203448ff1ec93` |
| loyalty-earning | `474a4f0708042ac4f719f1d01e193ad6bb94884b17ef986fd208846b35be2443` |
| loyalty-integration-bridge | `9bd08086c61c5cecbf706f8448e01b22e2478dfc5676669946e862c1fa2260eb` |
| loyalty-mobile-bff | `b111df98d4309930675687851a71227d3b25a70cf8a6bedfd22612ea80f2b982` |
| loyalty-redemption | `8dab3c3643c403c9bd09f3a5fdc15f8c47e1463d71798b18a1682b4cd669a875` |
| module-runner A | `7f514b0cec0cf6f728291f95e5060006f4b481865e13cb456cec243d83539da0` |
| module-runner B | `b6a83305ab9b58c77f198da4b748b54d12fe1fd5333d12f7fdb4b189aec9d144` |
| module-runner C | `3c4cec5a8742962ea3d8b5b71ff2fcf685da3b84ce1facf23b02209b64e44f50` |

Bảy image dịch vụ được cố định theo bản build. Runner được dựng riêng cho từng hồ sơ. Ba image có cùng danh sách lớp hệ thống tệp.

## Kiểm thử module

| Ca | Ticket | Nội dung đối chiếu trong lab |
|---|---|---|
| MOD-BEP-01 | 01, 06 | Chọn gói v1 trên P1, mô phỏng LOCAL được 23 điểm và OTHER được 0. B và C thử cả phản hồi P1 đến muộn sau khi chuyển P2. A chỉ có một Program. |
| MOD-T01 | 02, 04, 05 | **Đạt phần kỹ thuật, chờ xác nhận độc lập.** Chạy SDK đóng gói, kiểm tra chữ ký hàm, giới hạn, quyền và đầu ra. Nộp ngay gói đã dựng cho dịch vụ đang chạy. |
| MOD-T02 | 05, 06 | Nộp đồng thời, gửi lại, từ chối thay nội dung cùng mã và phiên bản. Tra được người nộp, checker và người cấp quyền. |
| MOD-T03 | 06, 07 | Tự duyệt và sai vai trò bị chặn. Tách duyệt gói, cấp quyền, duyệt rule. Kiểm tra Opt-in theo lúc mua, giao dịch 0 điểm và phát lại. |
| MOD-T04 | 01, 02, 06, 10 | Đổi người dùng, Program, Host Bank và quyền đọc. Chặn tham chiếu của P1 gửi thẳng tới P2. Thử gọi gói đã thu hồi. Số lần phân loại thành công ghi trong log của runner không tăng sau khi thu hồi. |
| MOD-T05 | 08 | So sánh hai phiên bản cùng hạn mức mô phỏng. Gửi đúng mốc v2, gửi muộn trước mốc 1 microgiây rồi gửi sau mốc. Các khoản 23, 23 và 4 dùng trọn trần 50, giữ nguyên khi phát lại. |
| MOD-T06 | 02, 03, 09 | Nguồn sai kiểu, quyền, đơn vị, thiếu tham chiếu, quá cũ hoặc ở tương lai. Phục hồi mẫu đúng biên 60 giây. Khi dừng runner, nhóm độc lập nhận 2 điểm, nhóm còn thiếu nhận 11 khi phục hồi. |
| MOD-T07 | 10, 11 | Tra hai quyết định 7 và 0 điểm trên BEP sau khi thu hồi và tắt runner. Đối chiếu mã hồ sơ và phiên bản. Thử căn cứ nguồn bằng ca quan sát riêng. |
| MOD-T08 | 08, 10, 12 | Ngừng hỗ trợ chặn nháp và phát hành. Thu hồi khi đang chờ, khởi động lại Earning, duyệt chính sách kế tiếp dùng v1, nhận 9 điểm cho giao dịch mới. |

**Đối soát sau thu hồi.** Bài cuối giữ lại một giao dịch cần tra soát trên mỗi P1. Bộ đối soát phải báo `unresolved earn source` cho tình huống này. Kiểm tra riêng hàng đợi đúng phiên bản, các khoản đã hoàn tất, số biên nhận và hai số dư. Không xóa hồ sơ chờ hoặc ghi điểm bù để làm sạch báo cáo. Dừng mở rộng khi có chênh lệch khác.

## Kiểm thử workflow

| Ca | Ticket | Nội dung đối chiếu trong lab |
|---|---|---|
| WF-BEP-01 | 01, 06 | Hai phiên BEP tạo và xác nhận. Luồng tắt tích hợp và luồng quan sát cùng cho 17 điểm. Đối chiếu mã biên nhận trong từng lần chạy. |
| WF-T01 | 01, 03, 06 | Tự duyệt, chỉ đọc, sai Program, hết hạn, sai phiên bản, quyết định từ chối và phê duyệt hợp lệ. |
| WF-T02 | 02, 04, 05 | Gửi song song, mất phản hồi BEP, cùng khóa sau tải lại, HTTP 409, mất phản hồi tạo instance và tìm lại cả trường hợp đã kết thúc. |
| WF-T03 | 06, 07 | Kết quả đến trước WAIT, sai bước, gửi trùng, lỗi 404, 409 và 503 trước khi nhận tín hiệu, mất phản hồi sau khi nhận, timer ngắt và tranh chấp với hủy. Biến của workflow không thay thế quyết định Core. |
| WF-T04 | 08 | Cắt phản hồi PATCH sau khi Earning áp dụng, khởi động lại Core, thử sai bằng chứng và xác nhận lại quyết định gốc. Sai biên nhận buộc tra soát. |
| WF-T05 | 03, 04 | Đổi phiên bản định nghĩa giữa hai hồ sơ, lưu trữ nháp và thử yêu cầu hai cấp khi lab chỉ hỗ trợ một cấp. |
| WF-T06 | 04, 09, 10 | Mất kết nối trong lúc quan sát và điều phối. Giữ yêu cầu ban đầu, cảnh báo quá hạn. Tích điểm theo rule đang hiệu lực tiếp tục. |
| WF-T07 | 01, 05, 11 | Dùng lại mã tại các môi trường khác nhau, kiểm tra quyền nhân viên và khóa dịch vụ. Kiểm tra các khóa lab và mẫu định danh đã biết trong log và báo cáo. Phép kiểm tra này chưa thay thế đánh giá an toàn thông tin độc lập. |
| WF-T08 | 12 | **Hoãn theo đặc tả.** Chờ phê duyệt hợp đồng ngoại lệ cashback. Khi triển khai phải tra cùng mã Bank order nếu callback trùng, trễ hoặc chưa rõ. Không phát lệnh mới, không giải phóng Reservation do timeout. |
| WF-T09 | 09, 11 | Chuyển từ BPM giả lập sang Rochallor. Hồ sơ đã tạo giữ bên điều phối cũ, hồ sơ mới theo tuyến mới. |
| WF-T10 | 05, 07, 10, 12 | Tạm dừng tiếp nhận, thử khởi động lại hai phía lệch thời điểm. Đối chiếu khóa gốc, lịch sử và kết quả trước khi mở lại. |

## Kiểm tra bổ sung sau rà soát

- Lỗi trình duyệt tái hiện khi lần mô phỏng thứ hai trả về sau khi lưu. Admin BFF từ chối đúng với HTTP 403 nhưng phản hồi mô phỏng cũ che mất lỗi. `5d17267` khóa nút lưu và mô phỏng khi đang xử lý. Bài Chrome giữ phản hồi lại, xác nhận nút bị khóa, rồi kiểm tra HTTP 403 và lỗi hiển thị. Đã qua bốn lượt trên image mới.
- Earning từng trả 403 khi người nộp tự duyệt nhưng thiếu nhật ký từ chối. `543bd4a` ghi mã lý do sau khi giao dịch thất bại đã quay lui. Test xác nhận trạng thái `SUBMITTED`, đúng một bản ghi `ModuleBlocked`, đúng digest và không có ghi chú do người gọi cung cấp.
- Bài Core tại `593e542` kiểm tra tuyến PAUSED khi khóa bị thiếu. Máy chủ HTTP thử nghiệm trả về trang kết quả rỗng, sai phiên bản, nhiều kết quả, sai lần chờ và sai loại bước. Không có yêu cầu tạo lại instance hoặc gửi tín hiệu. Đây là kiểm tra hợp đồng riêng của relay.
- Bài Earning tại `1a708db` kiểm tra nguồn siết quyền và nhận dạng module sau khi bị chặn. Giữ thông tin phân loại đã chốt để tra cứu, bỏ quyền dùng nhóm đó cho lần cấp mới.

## Giới hạn nghiệm thu

- Trong 24 ticket, tiêu chí về đội độc lập ở ticket 04 của SDK (ca MOD-T01) còn chờ xác nhận. Người triển khai đã tự chạy lại từ gói sạch. Các dấu kiểm trong ticket chỉ áp dụng cho phạm vi lab.
- Về workflow, WF-T08 là quyết định hoãn được lưu tại ticket 12. Việc ghi nhận quyết định này đã hoàn tất. Chưa triển khai hay chạy ca ngoại lệ cashback.
- Đã kiểm tra cổng quan sát chỉ đọc và kết quả 0 điểm sau thu hồi qua các ca riêng. Chưa thử dữ liệu ngân hàng thật, nhiều bên thuê dùng chung runner hoặc việc chuyển hồ sơ đang xử lý giữa hai BPM.

## Điều kiện mở rộng

| Phạm vi | Quyết định | Phụ trách và phê duyệt |
|---|---|---|
| A/P1, B/P1, C/P1 | Tiếp tục lab, cách ly v2 trong diễn tập. Giữ OFF bên ngoài lab. Xử lý hồ sơ chờ trước khi đề nghị mở. | Đội Loyalty và vận hành chuẩn bị bằng chứng. Chủ Program, an toàn thông tin và QA ngân hàng phê duyệt. |
| B/P2, B/P3 và C/P2 | Giữ nguyên cấu hình. Kiểm thử phân quyền chưa thay thế nghiệm thu nghiệp vụ độc lập của từng Program. | Chủ Program tương ứng duyệt phạm vi và nguồn dữ kiện. |
| BPM riêng, worker, ngoại lệ chi tiền | Hoãn đến khi có hợp đồng và kế hoạch xử lý sự cố được duyệt. | Đội tích hợp ngân hàng cùng vận hành thanh toán và kiểm soát rủi ro. |

Chỉ thử một Program tại một thời điểm. Xác minh nguồn gốc mã, giới hạn tài nguyên, xác thực dịch vụ, bảo toàn lịch sử, thử tải theo số liệu ngân hàng và có người duyệt rõ tên. Đối chiếu tuần tự các chế độ OFF, OBSERVE và COORDINATE. Nếu sai quyền, mất liên kết hoặc lệch sổ, dừng tiếp nhận mới, giữ hồ sơ cũ đúng bên xử lý và đối soát trước khi thử lại. Chưa có phê duyệt cho một đợt triển khai ngoài lab.

## Standards

Rà soát từ `ad7d5c6` đến `6f46452`. Các thay đổi ở `a02673d` xử lý sáu điểm sai hợp đồng và hai nhận xét thiết kế.

1. `RuleWorkflows.enqueue` từng bỏ qua tuyến đã lưu khi mất khóa. Kiểm tra PAUSED và COORDINATE diễn ra cả khi khóa bị thiếu.
2. `PolicyEvaluator` từng nhập lại quan sát cũ thiếu tham chiếu sau khi nguồn siết quyền. `PolicyFacts.restore` đối chiếu lại phạm vi, kiểu, đơn vị và yêu cầu tham chiếu.
3. `BankModules.populate` từng ghi đè phân loại đã có khi thu hồi. Giữ nguyên nhóm, lý do và chi phí đã lưu. Tách nguyên nhân dừng sang `blockedReason`.
4. `DryRunService` dùng giao dịch chỉ đọc, không thể khóa chia sẻ quyền module trên PostgreSQL. Đã sửa biên giao dịch và kiểm thử cả hai đường mô phỏng.
5. `_module` từng trùng tên dữ kiện hợp lệ. Khóa nội bộ `_module.evidence` nằm ngoài cú pháp tên dữ kiện.
6. OpenAPI từng bỏ sót giá trị null của trường mở rộng cho hồ sơ cũ. Đã chỉnh hợp đồng Admin BFF, Core và Earning.
7. Hai chỗ xác minh WAIT khác nhau. Dùng chung `atWait` để xác nhận loại bước, mã thực thi và số lần thử.
8. Bỏ tham số boolean luôn bằng false ở hàm mô phỏng.

**Tổng cộng 8 phát hiện.** Rủi ro lớn nhất là bỏ qua tuyến đang tạm dừng sau khi mất khóa.

## Spec

1. WF yêu cầu đúng biên nhận của Earning. Core từng bỏ qua nội dung phản hồi PATCH. Đã đối chiếu rule, Program và mã hồ sơ trước APPLIED. Biên nhận sai chuyển REVIEW.
2. WF yêu cầu giới hạn quyền theo dịch vụ. Tách khóa quản trị Core, khóa Rochallor, khóa BPM và khóa mô phỏng. Thử gọi chéo bằng từng khóa.
3. WF yêu cầu giữ khóa qua các lần gửi lại. Studio từng mất khóa khi tải lại. Giữ UUID của lần gửi chưa nhận phản hồi trong phiên tab theo Program, rule và phiên bản. Thử hủy phản hồi sau khi máy chủ đã ghi.
4. WF yêu cầu tín hiệu sau timer và tranh chấp với hủy. Đã thêm định nghĩa có timer và thử hai lệnh đồng thời trên engine thật.
5. MOD yêu cầu giữ kết quả đã chốt khi thu hồi. Đã tách lý do dừng khỏi phân loại được lưu.
6. MOD yêu cầu kiểm tra quyền trên mọi đường mô phỏng. Đã sửa giao dịch của đường chạy theo mã rule và thử lại bằng tài khoản chỉ đọc.

**Tổng cộng 6 phát hiện.** Rủi ro lớn nhất là ghi APPLIED trước khi đối chiếu biên nhận. Hai mục về bảo toàn bằng chứng và mô phỏng cũng xuất hiện ở nhóm Standards.
