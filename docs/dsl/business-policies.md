# Chính sách nghiệp vụ và Policy Studio

**Phạm vi hiện tại.** Earning chạy bảng quyết định [DSL v1](../supporting-artifacts/sample-dsl-library.md) và chính sách tích điểm DSL v2. Core thực thi tư cách thành viên, ghi sổ, hoàn tiền và hết hạn. Redemption kiểm tra điều kiện đổi thưởng. Campaign giữ ngân sách lượt dự thưởng. Mỗi ngân hàng có một môi trường độc lập. Kết quả lab dùng dữ liệu giả lập.

**Mặc định của hồ sơ ngân hàng.** Khách mua ngày 18/12, gia nhập ngày 19/12 và ngân hàng gửi giao dịch vào ngày 19/12 thì nhận **0 điểm**. Mốc dùng để xét là `occurredAt`. Để cho phép ngoại lệ phải có cả hạn mức thời gian ở cấp ngân hàng và chính sách v2 được duyệt từ trước cho đúng chương trình. Môi trường tương thích dùng một chương trình và tra cứu thành viên hiện tại. Bật `earning.event-time-targets=true` như trong các [hồ sơ ngân hàng](../deployments/README.md) để xét lịch sử và phân tách đích.

## Thực hành trong lab

1. Qua cổng nội bộ, mở `/policy-studio/index.html` trên Admin BFF. Dùng chính đường dẫn này trong khung nhúng cùng nguồn của BEP. Cổng phải cung cấp danh tính nhân viên và quyền theo chương trình. Ô mã truy cập chỉ dùng Bearer trong phiên trang. Tránh đặt mã vào URL hay cấu hình.
2. Chọn chương trình, **Tải phiên bản**, chọn nguồn. Cảnh báo hiển thị giới hạn mới và số mục chờ khi vượt ngưỡng. Bảng nhập điều kiện và chế độ JSON dùng chung một cấu hình. Có thể sửa biểu thức có dấu ngoặc rồi chuyển lại bảng.
3. Chọn **Biểu thức và JSON**, nhập tài liệu bên dưới. `amount` là số tiền do Bridge chuẩn hóa cho Earning. Với VND trong ví dụ này, 10.000 đồng tạo ba quyền lợi 100 điểm, sau đó cùng chia trần 100.
4. Trong **Mô phỏng**, dùng một mẫu rồi chạy lại với hai mẫu có cùng khách và ngày. So sánh kết quả trước khi lưu. Chạy theo lịch sử để xem số người, điểm, giá trị quy đổi và từng chênh lệch. Xử lý dữ liệu thiếu trước khi gửi duyệt.
5. Chọn thời điểm bắt đầu theo giờ trình duyệt hoặc để trống để áp dụng khi duyệt. Lưu một bản mới rồi **Gửi duyệt**. Người khác có quyền kiểm tra hồ sơ, đối chiếu phiên bản, xác nhận quyết định bằng bằng chứng BEP. Đối chiếu lại mã giao dịch sau khi phát hành.

### Dùng module ngân hàng trong lab

Trong [lab mở rộng](../supporting-artifacts/extension-lab.md), mở **Gói module của ngân hàng** và nộp JSON do Bank Module SDK tạo. Checker kiểm tra mã, quyền đọc, mẫu kiểm thử và dấu định danh. Sau khi được duyệt, quản trị viên cấp quyền riêng cho từng chương trình.

Chọn nguồn `CARD_SPEND`, chọn **Hàm phân loại** và dùng điều kiện `moduleGroup == 'LOCAL'`. Studio lưu `module` gồm `id`, `version` và `digest`. Với mẫu `merchant` v1, nhập `mcc` dạng chuỗi bốn chữ số. Mã `5411` trả về `LOCAL` và `PARTNER`, mã `7011` trả về `OTHER` và `REGULAR`. So sánh tối đa 100 mẫu trên hai phiên bản đã cấp trước khi gửi duyệt rule.

Khi hồ sơ ở `APPLYING`, người duyệt gốc xác nhận lại bằng bằng chứng ban đầu. Dùng **Đối chiếu workflow** để kiểm tra bên điều phối, bước chờ và cảnh báo. Tra cứu quyết định bằng mã giao dịch để xem phiên bản gói, kết quả và căn cứ đã lưu. Nếu thiếu căn cứ hoặc quyền đã bị thu hồi khi hồ sơ còn dở, chuyển tra soát. Giao dịch trước Opt-in vẫn tuân theo mặc định ở trên.

### Chính sách mẫu

[Schema cấu trúc v2](schema/earning-policy-v2.schema.json) phục vụ công cụ soạn thảo. Dịch vụ còn kiểm tra kiểu, tên, hạn mức, hiệu lực, xung đột và bằng chứng phê duyệt. Bộ mẫu v1 giữ nguyên để tái hiện các bảng trước đây.

```json
{
  "dslVersion": 2,
  "earnSource": "CARD_SPEND",
  "eligibleWhen": "amount > 0 && currency == 'VND'",
  "facts": [
    {"name": "basePoints", "version": 1, "type": "NUMBER", "expression": "amount / 100"}
  ],
  "window": "DAY",
  "limit": 100,
  "split": "PROPORTIONAL",
  "groups": {"offers": "STACK"},
  "benefits": [
    {"key": "base", "group": "offers", "priority": 0, "when": "true", "points": "basePoints", "balance": "BOTH", "proportional": true},
    {"key": "card", "group": "offers", "priority": 1, "when": "true", "points": "basePoints", "balance": "BOTH", "proportional": true},
    {"key": "bonus", "group": "offers", "priority": 2, "when": "true", "points": "basePoints", "balance": "BOTH", "proportional": true}
  ]
}
```

### Đầu vào mô phỏng

```json
[
  {"subject": "A", "day": "2026-12-19", "facts": {"amount": 10000, "currency": "VND"}},
  {"subject": "A", "day": "2026-12-19", "facts": {"amount": 10000, "currency": "VND"}}
]
```

Khi trần nguồn còn ít nhất 100, lần đầu chia `base=34`, `card=33`, `bonus=33`. Lần thứ hai còn 0. Tổng cộng 100 điểm xét hạng và 100 điểm đổi thưởng. Với trần nguồn 15, mỗi quyền lợi nhận 5. Hai lần chạy mô phỏng độc lập khởi tạo bộ đếm riêng.

## Mô hình dữ kiện và điều kiện

- Khai báo dữ kiện theo thứ tự phụ thuộc. Dùng tên duy nhất, phiên bản nguyên dương và kiểu `NUMBER`, `BOOLEAN` hoặc `TEXT`. Mỗi chính sách tối đa 64 dữ kiện, 64 nhóm và 64 quyền lợi. Biểu thức tối đa 2.048 ký tự, mặc định 128 token, tối đa 256.
- Dữ kiện sẵn có gồm `amount`, `currency`, `tier`, `multiplier`, `membershipHours`, `merchantCategory`, `mcc`, `paymentType`, `termMonths`, `dayOfWeek`, `hour`, `channel`, `country` và `merchantId`. Ngày trong tuần từ 1 đến 7, tính từ thứ Hai theo múi giờ ngân hàng.
- Các phép tính dùng số thập phân. Hỗ trợ `+`, `-`, `*`, `/`, `==`, `!=`, `<`, `<=`, `>`, `>=`, `!`, `&&`, `||` và dấu ngoặc. Chuỗi dùng nháy đơn. Sai kiểu bị từ chối. Thiếu giá trị hoặc chia cho 0 có thể trả về `UNKNOWN`. Điều kiện chưa xác định giữ nhóm liên quan chờ bổ sung.
- Mỗi quyền lợi khai báo `balance` là `QUALIFYING`, `REDEEMABLE` hoặc `BOTH`. Làm tròn điểm xuống. Điểm âm bị từ chối. `cap` riêng yêu cầu đủ cho cả khoản cấp. `maxUses` giới hạn số lượt. Số ưu tiên nhỏ đi trước và phải duy nhất. Giữ ổn định `key` khi chuyển phiên bản để tiếp tục đếm cùng quyền lợi.
- `STACK` cộng các quyền lợi đủ điều kiện. `BEST_OF` chọn điểm nhận được cao nhất sau trần và đòi hỏi các ứng viên cùng loại số dư. `PRIORITY` chọn ứng viên đầu tiên đủ điều kiện. `EXCLUSIVE` kiểm tra từng cặp trước khi phát hành và khi chạy. Có thể chứng minh hai điều kiện đơn trên cùng trường loại trừ nhau, ví dụ `amount < 10` và `amount >= 10`. Hai dấu bằng tại mốc 10 hoặc điều kiện phức tạp chưa chứng minh được sẽ bị chặn với `EXCLUSIVE_CONFLICT`. Dùng `PRIORITY` khi nghiệp vụ cho phép nhiều điều kiện đúng và đã chọn thứ tự.
- `split` quyết định chia trần chung theo ưu tiên hoặc tỷ lệ phần dư lớn nhất. Cờ `proportional` của từng khoản cấp quy định việc thu hồi theo tỷ lệ khi hoàn một phần. Hai lựa chọn này có mục đích khác nhau.

### Đơn vị và tiền tệ

`membershipHours` và `hour` tính theo giờ, `termMonths` theo tháng. Biểu thức `amount + membershipHours` luôn bị từ chối. Với chính sách v2 cũ chưa khai báo đơn vị, công thức như `amount / 100` vẫn dùng được. Khi khai báo `amountCurrency` hoặc `unit`, giá trị cấp điểm phải là hằng số, tỷ số không đơn vị (`SCALAR`) hoặc `POINT`. Chỉ cộng, trừ và so sánh các đại lượng tương thích. Tỷ số của hai đại lượng cùng đơn vị là số vô hướng. Không nhân hai đại lượng có đơn vị.

Ví dụ đặt `amountCurrency` là `VND`. Dữ kiện `balance` kiểu `NUMBER` đọc trường `funds` từ nguồn `scores` bên dưới, với `unit` là `VND`. Khai báo lần lượt `average` bằng `(balance + amount) / 2` và `price` bằng `100`, cùng đơn vị VND. Dùng `average / price` làm công thức điểm. Số dư 10.000 VND và giao dịch 20.000 VND cho 150 điểm. Giao dịch sai tiền tệ được 0 điểm, thiếu tiền tệ thì chờ.

## Cấu hình tại môi trường ngân hàng

Đây là các thuộc tính Spring của Earning do người vận hành triển khai. Các giá trị sau chỉ dùng để thử một chương trình. Chúng nằm ngoài file cấu hình `profile.json` của bộ biên dịch triển khai. Đưa khóa dịch vụ vào kho bí mật. Mỗi connector chỉ nhận các trường và chương trình được cấp quyền.

```yaml
bank:
  policy:
    bank:
      lookback-hours: 48
      rejoin-hours: 0
      max-tokens: 160
      late-hours: 72
    programs:
      1:
        lookback-hours: 24
        min-history-days: 90
        locked-fields:
          restoreCap: "false"
        single-approval-members: 100
        single-approval-points: 10000
        single-approval-amount: 50000
    campaigns:
      80:
        max-points: 5000
        mandatory-from: "2027-01-01T00:00:00Z"
    valuation:
      currency: VND
      amount-per-point: 5
    sources:
      scores:
        programs: [1]
        fields:
          rating: NUMBER
          funds: NUMBER
        units:
          funds: VND
        service-key: ${SCORE_FEED_KEY}
        timeout-millis: 1500
earning:
  event-time-targets: true
  recovery:
    batch-size: 20
    retry-seconds: 60
    warning-count: 500
    warning-hours: 24
```

Cấp thấp hơn chỉ được thu hẹp quyền. Khi có `campaignId`, Earning áp dụng cả giới hạn chiến dịch và giữ liên kết này qua phiên bản kế tiếp. `max-points` áp dụng cho bản mới và được kiểm tra lại lúc phát hành. Nếu có `mandatory-from`, những giao dịch từ mốc đó trở đi của bản đã chạy cũng phải theo trần mới. Ví dụ đã dùng 6.000 điểm khi trần giảm từ 10.000 xuống 5.000 thì phần còn lại là 0. Mỗi thay đổi cấu hình triển khai cần lưu bằng chứng cùng bản phát hành.

`locked-fields` khóa giá trị đơn theo đường dẫn trong chính sách đã điền mặc định, kể cả `benefits.0.balance`. Đặt tại cấp ngân hàng, chương trình hoặc chiến dịch. Ví dụ, khóa `lookbackHours` ở `"0"` cho P2 thì chiến dịch con không được bật xét giao dịch trước đăng ký. Kiểm tra cả lúc tạo và phát hành.

`historyDays` là số ngày giữ tối thiểu cho từng quyết định, từ 30 đến 36.500, đủ cho cửa sổ xét lùi, tái tham gia và kỳ chốt cộng phần trễ. Giới hạn `min-history-days` cao nhất được áp dụng nếu bản nháp bỏ trống. Lịch sử đã chốt được bảo vệ đến `retainUntil` trong API tra quyết định. PostgreSQL chặn xóa hàng hoặc rút ngắn mốc còn hiệu lực. Khi không khai báo ở bất kỳ cấp nào, quyết định không có mốc bảo vệ riêng. Hết hạn không tự xóa dữ liệu. Ngân hàng cần có chính sách riêng cho nguồn, bản sao lưu, sổ cái và việc dọn dữ liệu.

### Nguồn ngoài

Bật `bank.policy.sources.<nguồn>.require-reference=true` cho nguồn nghiêm ngặt. Mỗi quan sát phải có `reference` là mã tham chiếu tối đa 64 ký tự chữ, số, gạch dưới hoặc gạch ngang và `units` là ánh xạ đơn vị theo trường. Không dùng định danh khách hàng làm tham chiếu. Chỉ xét quan sát trong đoạn đóng từ `occurredAt - maxAgeSeconds` đến `occurredAt`. Dữ liệu cũ thiếu tham chiếu sẽ không được chọn khi bật chế độ này.

Ví dụ khai báo một dòng trong `facts`.

```json
{"name": "score", "version": 1, "type": "NUMBER", "source": "scores", "field": "rating", "maxAgeSeconds": 900}
```

Connector gửi `POST /programs/1/policies/facts/scores` đến Earning kèm `X-Service-Key` và ba trường `customerId`, `observedAt`, `fields`. Mã khách đã ánh xạ trong Core có thể âm. Cùng nguồn, chương trình, khách và mốc quan sát phải có cùng nội dung và đơn vị. Mỗi quan sát lưu đơn vị tại lúc nhận. Khi đổi đơn vị nguồn, quan sát cũ thiếu hoặc khác đơn vị không được dùng để cấp điểm. Nếu triển khai đặt thêm `url`, dịch vụ có thể đọc bằng GET với `programId`, `customerId`, `at` và khóa nguồn trước khi khóa hạn mức. Thời gian chờ tối đa 5.000 ms. Tại thời điểm giao dịch chỉ dùng quan sát trong 900 giây trước đó hoặc đúng mốc. Dữ liệu đến sau vẫn cần có thời điểm quan sát hợp lệ. Tệp và Kafka cần adapter đưa dữ kiện về hợp đồng đồng bộ này.

### Nâng cấp dữ kiện dùng chung

Trong **Dữ kiện dùng chung và nâng cấp theo lô**, nhập tên và phiên bản. Chọn tối đa 100 bản trong cùng chương trình có cùng định nghĩa cũ. Giữ tên và kiểu, tăng phiên bản rồi lưu mô phỏng 30 ngày. Người tạo gửi duyệt tập đã chọn. Một bản thay đổi khiến toàn bộ lô phải được chọn lại. Phê duyệt nâng cấp sửa các bản nháp hoặc tạo bản kế tiếp cho chính sách đang chạy. Chỉ sau bước duyệt phát hành riêng mới thay đổi cách tính điểm. Các bản ngoài tập đã chọn tiếp tục dùng định nghĩa cũ.

## Tính điểm và khôi phục

| Tình huống | Cách xử lý |
|---|---|
| Đăng ký lần đầu | `lookbackHours=0` mặc định. Khi bật ngoại lệ, kiểm tra định danh, mốc mua và mốc gia nhập. Chỉ xét đích đã được phép khi đóng băng kế hoạch. Hồ sơ quá hạn chốt 0. |
| Tái tham gia | `rejoinHours=0` loại khoảng đã rời chương trình. `waitingHours` có thể đặt thời gian chờ sau khi kích hoạt. Khách rời bằng `POST /v2/me/programs/{programId}/opt-out`. Core khóa bản ghi hội viên, xử lý lô hết hạn và xét lại hạng trước khi trả kết quả tái tham gia. Mã thành viên và số lượt đã dùng trong kỳ `LIFE` được giữ nguyên. Sau `CLOSED`, dịch vụ định danh phải xác minh lại, sau đó khách vẫn cần chủ động đăng ký. |
| Chọn tỷ lệ | Mặc định dùng phiên bản ngày mua. `enrollmentRate=true` lấy phiên bản ngày gia nhập cho ngoại lệ, vẫn tính kỳ hạn mức theo ngày mua. Tránh suy ra hạng cũ từ hạng hiện tại. |
| Một chương trình thiếu lịch sử | Core trả `HISTORY_UNKNOWN` khi gọi với `includeGaps=true`. Giữ đích đó chờ phục hồi, các chương trình đủ căn cứ tiếp tục độc lập. |
| Thiếu dữ kiện | `WAITING_FACTS` giữ nhóm phụ thuộc. Khi có trần chung hoặc trần nguồn, giữ cả tập cạnh tranh. Nhóm độc lập có thể ghi trước. Core chỉ nhận phần bổ sung giữ nguyên từng khoản đã chốt. |
| Kỳ hạn mức | `DAY`, `MONTH`, `LIFE`. Mặc định xử lý theo thứ tự nhận. Khi đổi phiên bản, giữ mức đã tiêu, trừ khi người duyệt chấp nhận `reset=true`. Đổi loại kỳ cũng cần phê duyệt `reset=true`. Bộ đếm nguồn cũ chuyển sang `cap_history`. Nếu còn bằng chứng đã cấp nhưng mất bộ đếm, xử lý `CAP_HISTORY_UNKNOWN` trước khi phát lại. |
| Chốt kỳ | `closeAfterHours>0` giữ `WAITING_CLOSE` đến sau cuối ngày hoặc tháng và xử lý theo thời gian phát sinh. `REVIEW_LATE` trong cửa sổ `lateHours` cần mô phỏng bù. `OUTSIDE_WINDOW` ngoài cửa sổ. Bút toán bù dùng quy trình điều chỉnh có duyệt. |
| Chạy so sánh | `shadow=true` lưu `SHADOW` hoặc `SHADOW_ERROR`. DSL v1 đang hoạt động tiếp tục cấp điểm. Dự báo đọc trần nguồn còn lại trước khoản cấp v1 hiện tại và không trừ trần thật. Khi phiên bản so sánh đang chờ bị lệch, ghi lỗi so sánh và tiếp tục xử lý v1. |
| Hoàn và thiếu hụt | Core tính trên số điểm thực cấp. Mặc định cho âm và giữ hạn mức đã dùng. `floorRedeemable` trừ phần đã giữ trước khi xác định số có thể thu. `floorQualifying` bảo vệ số dư xét hạng. Xem thiếu hụt tại `GET /reconciliation/recovery-shortfalls`. |
| Hoàn lại hạn mức | `restoreCap=true` lưu điều kiện lúc cấp. Core phát `loyalty.ledger.cap_released.v1` theo khoản thu thực tế. Earning khử trùng theo mã sự kiện. Điểm đã cấp một phần chịu hoàn ngay. Phần cấp bổ sung chịu tỷ lệ đã hoàn ở cùng giao dịch ghi sổ. |
| Hạn dùng | `expiryMonths` từ 1 đến 1.200 cho lô mới, mặc định theo chương trình và hạng. Khi hết hạn, bảo toàn điểm đang giữ. Nếu giảm hạn lô cũ, thực hiện quy trình riêng bên dưới. |

## Phê duyệt, lịch và đối soát

Tất cả đường dẫn chính sách qua Admin BFF bắt đầu bằng `/programs/{programId}/policies`. Xem [OpenAPI Admin](../openapi/loyalty-admin-bff.yaml), [Earning](../openapi/internal/loyalty-earning.yaml) và [Core](../openapi/internal/loyalty-core.yaml).

| API | Phạm vi |
|---|---|
| `POST /simulate` | Gửi `policy` và `samples` tối đa 1.000 mẫu, hoặc `from` đến trước `to` tối đa 10.000 dòng lịch sử. Thêm `campaignId` khi có. |
| `GET /decisions?eventId=…` | Phiên bản, kỳ, trạng thái, quyền lợi, số điểm và dấu hiệu đang giao. Dữ kiện thô được giữ trong Earning. |
| `GET /pending` | Đếm quyết định chờ dữ kiện, chờ chốt, đến muộn và yêu cầu ghi sổ đang chờ. Cảnh báo theo tuổi hoặc số lượng. Kiểm tra thêm những sự kiện chưa xác định được đích ở Bridge và Earning. |
| `GET /limit-changes` | Các bản chịu ảnh hưởng của trần cấp trên và mốc bắt buộc nếu có. |
| `GET /dependencies?fact=…&version=…` | Danh sách phụ thuộc, phiên bản và trạng thái. |
| `POST /upgrades`, `GET /upgrades/{id}`, `POST /upgrades/{id}/submit` | Lưu đề xuất, đọc lại và gửi duyệt `FACT_UPGRADE`. Gửi `previousVersion`, `replacement` và danh sách `rules` gồm `ruleId`, `version`. |

- Tạo rule tại `POST /programs/{programId}/rules` với `earnSourceId`, `dslJson`, tùy chọn `campaignId`, `effectiveFrom`, `effectiveTo`. Gửi `PATCH /rules/{ruleId}` với `status=ACTIVE` để nhận mã hồ sơ. Core xác minh checker qua `POST /approval-requests/{requestId}/confirm`. Chỉ một cấp duyệt được hỗ trợ. Vượt ngưỡng hoặc thiếu bằng chứng khi có giới hạn thì chặn. Dùng cùng hồ sơ khi mất phản hồi. Trạng thái `REVIEW` cần kiểm tra trước khi tạo lại.
- Phiên bản kế tiếp tham chiếu `previousRuleId`, có mốc bắt đầu tăng dần cho cùng chương trình và nguồn. V2 dùng khoảng bao gồm đầu, loại cuối. Lưu mốc hiệu lực dưới dạng thời điểm có độ lệch UTC để phân biệt hai lần trùng giờ địa phương khi kết thúc giờ mùa hè. V1 giữ ngày cuối bao gồm. Quay về v1 bằng một bản kế tiếp `shadow=true` sau khi kiểm tra rule v1 sẵn sàng. Để quay về nội dung v2 cũ, sao chép nội dung đó và tham chiếu bản mới nhất. Tránh lưu trữ hoặc sửa trực tiếp bản đã phát hành.
- Mô phỏng lịch sử đọc phạm vi của chương trình. Mỗi lượt tạo bộ đếm riêng cho khoảng đã chọn. Không suy diễn số đã dùng ngoài khoảng này. Chọn đủ kỳ, nhất là trần tháng hoặc trọn đời. Báo cáo trả tối đa 100 mẫu và 100 chênh lệch. `affectedPoints` cộng thay đổi tuyệt đối lớn hơn giữa hai số dư của từng giao dịch. `affectedAmount` nhân tổng thay đổi tuyệt đối của điểm đổi thưởng với đơn giá cấu hình. Đây là ước tính tác động, chưa bao gồm tỷ giá, mua lại nghĩa vụ hay giá vốn từng phần thưởng.
- Để giảm hạn một lô cũ, gửi `POST /programs/{programId}/expiry-conversions` gồm `cohortId`, `months`, `graceDays`. Kiểm tra số còn lại, hạn gốc và hạn dự kiến trong hồ sơ `EXPIRY_CHANGE`. Sau duyệt, dịch vụ gửi thông báo xác nhận bằng `POST /programs/{programId}/expiry-conversions/{requestId}/notice` với `receipt` và `X-Service-Key` riêng của Core (`bank.expiry.notice-key`). Ân hạn tính ngày theo lịch ngân hàng từ lúc Core nhận bằng chứng. Job chọn mốc muộn hơn giữa hạn mới và hết ân hạn. Giữ nguyên ledger gốc. Phải cung cấp dịch vụ thông báo thực tế.
- Để xác minh lại tài khoản vừa đóng, dịch vụ định danh gửi Core `POST /members/reverification` gồm `customerId`, `receipt`, `verifiedAt` với `X-Service-Key` riêng (`bank.identity.reverification-key`). Biên nhận cũ trước lần đóng gần nhất không đủ. Hai khóa được cấp riêng cho hệ thống tin cậy và mặc định không mở.
- Hàng đợi thử lại theo lô 1–200, khoảng cách 5–3.600 giây. Không xóa giao dịch hoặc chứng từ để làm mất cảnh báo. Khi đối soát, kiểm tra giao dịch gốc, đích theo chương trình, từng bút toán, hạn mức và sao kê độc lập. Không tự động đổi số dư dựa trên mô phỏng.

## Giá đổi thưởng

Lấy `pointCost` và `rewardRevision` từ `GET /v2/me/programs/{programId}/rewards`. Gửi phiên bản khách đã xác nhận trong `POST /v2/redemptions`. Bỏ qua phiên bản chỉ áp dụng cho giá gốc v1. Khi có lỗi `409 QUOTE_CHANGED`, tải lại danh mục và lấy xác nhận mới. Nếu chỉ mất phản hồi, dùng lại cùng khóa giao dịch.

Quản trị viên tạm dừng phần thưởng đang chạy bằng `PATCH /rewards/{id}` với `status=DRAFT`, `expectedVersion` hiện tại và tùy chọn `pointCost` mới. Mỗi lần tạm dừng tạo một phiên bản mới. Gửi `status=ACTIVE` rồi duyệt lại trước khi nhận đơn mới. Lệnh đã chấp nhận giữ giá và phiên bản ban đầu khi callback hoặc xử lý lại.

## Phạm vi cần nghiệm thu tại ngân hàng

Tách quyền maker và checker, giới hạn chương trình, định danh dịch vụ, bằng chứng từ nhà cung cấp, lịch lưu dữ liệu, khôi phục sự cố và tải kéo dài cần được kiểm tra trên môi trường của ngân hàng. Tầng chính sách hiện hỗ trợ tích điểm và các tùy chọn gắn với khoản cấp. Việc đổi biểu thức tùy ý ở mọi dịch vụ, tự động triển khai connector, duyệt nhiều cấp, chạy BPM bên ngoài và đăng ký mã nghiệp vụ của ngân hàng qua SDK đều nằm ngoài khả năng của bản chạy này.
