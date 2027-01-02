# 1. Bản đồ nghiệp vụ tổng thể HomeCare

Trước hết, cần phân biệt hai loại flow:

- **Service lifecycle:** khách đặt dịch vụ → tổ chức tiếp nhận → kỹ thuật viên thực hiện → khách nghiệm thu → đánh giá.
- **Commerce lifecycle:** khách mua sản phẩm/linh kiện → thanh toán → merchant xử lý đơn → giao hàng → đổi trả/bảo hành.

## 1.1. Use case tổng thể

```plantuml
@startuml HomeCare_UseCase_Overview
left to right direction
skinparam shadowing false
skinparam packageStyle rectangle
skinparam actorStyle awesome
skinparam roundcorner 8
skinparam ArrowColor #444444
skinparam UsecaseBackgroundColor #FFFFFF
skinparam UsecaseBorderColor #2B5B84

actor "Customer" as Customer
actor "Organization" as Org
actor "Technician" as Tech
actor "Platform Admin" as Admin

rectangle "HOMECARE PLATFORM" {
  package "Service Lifecycle" {
    usecase "Service Discovery" as UC1
    usecase "Booking Management" as UC2
    usecase "Manage Booking & Triage" as UC3
    usecase "Quotation" as UC4
    usecase "Technician Assignment" as UC5
    usecase "View Assigned Jobs" as UC6
    usecase "Update Progress & Evidence" as UC7
    usecase "Request Parts" as UC8
    usecase "Complete & Acceptance" as UC9
  }

  package "Commerce Lifecycle" {
    usecase "Product Discovery" as UC10
    usecase "Cart & Checkout" as UC11
    usecase "Manage Products & Orders" as UC12
    usecase "Order Tracking" as UC13
    usecase "Review, Return & Warranty" as UC14
  }

  package "Governance" {
    usecase "Manage Organizations & Users" as UC15
    usecase "Manage Catalog" as UC16
    usecase "Handle Disputes" as UC17
  }
}

actor "Payment Gateway" as Payment <<System>>
actor "Delivery / Fulfillment" as Delivery <<System>>

Customer -- UC1
Customer -- UC2
Customer -- UC4
Customer -- UC9
Customer -- UC10
Customer -- UC11
Customer -- UC13
Customer -- UC14

Org -- UC3
Org -- UC4
Org -- UC5
Org -- UC12
Org -- UC17

Tech -- UC6
Tech -- UC7
Tech -- UC8
Tech -- UC9

Admin -- UC15
Admin -- UC16
Admin -- UC17

UC11 -- Payment
UC13 -- Delivery

UC11 ..> UC2 : <<extend>>\n(Installation)
UC5 ..> UC6 : <<include>>
@enduml
```

Đây là sơ đồ use case ở cấp sản phẩm. Nó mô tả ai sử dụng chức năng nào, chưa mô tả điều kiện để chuyển trạng thái. Phần dưới sẽ đi vào mô hình quan hệ thực thể, các node và điều kiện chuyển tiếp.

### Mô hình quan hệ thực thể cốt lõi (Class Diagram)

```plantuml
@startuml HomeCare_Domain_Model
left to right direction
skinparam shadowing false
hide empty members

class Customer
class Household
class Device
class Provider as "Provider / Organization"
class ServiceOffering as "Service Offering"
class Technician
class Booking
class TechnicianAllocation as "Technician Allocation"
class WorkUpdate as "Work Update"
class WorkEvidence as "Work Evidence"
class Quotation
class ServiceReview as "Service Review"

class Merchant
class Product
class Inventory
class Cart
class Order
class OrderLine as "Order Line"
class PaymentAttempt as "Payment Attempt"
class OrderReturn as "Order Return"
class Warranty

Customer "1" --> "0..*" Household : quản lý
Household "1" --> "0..*" Device : chứa
Customer "1" --> "0..*" Booking : tạo & theo dõi
Device "0..1" ..> "0..*" Booking : liên kết tùy chọn
Provider "1" --> "0..*" ServiceOffering : cung cấp
Provider "1" --> "0..*" Technician : quản lý
ServiceOffering "1" --> "0..*" Booking : áp dụng cho
Booking "1" --> "0..*" TechnicianAllocation : phân công
Technician "1" --> "0..*" TechnicianAllocation : nhận lịch
Booking "1" --> "0..*" WorkUpdate : tiến độ
Booking "1" --> "0..*" WorkEvidence : bằng chứng
Booking "1" --> "0..*" Quotation : báo giá
Booking "1" --> "0..1" ServiceReview : đánh giá

Customer "1" --> "0..1" Cart : sở hữu
Cart "0..*" ..> "0..*" Product : chọn tạm
Cart "0..1" ..> "0..*" Order : checkout tạo
Merchant "1" --> "0..*" Product : kinh doanh
Product "1" --> "1" Inventory : tồn kho
Customer "1" --> "0..*" Order : đặt
Order "1" --> "1..*" OrderLine : gồm
OrderLine "0..*" --> "1" Product : tham chiếu
Order "1" --> "0..*" PaymentAttempt : thanh toán
OrderLine "1" --> "0..*" OrderReturn : đổi trả
OrderLine "1" --> "0..1" Warranty : bảo hành
Order "0..1" ..> "0..1" Booking : lắp đặt (tùy chọn)
@enduml
```

**Các quan hệ cần giữ rõ ràng**

| Quan hệ                 | Ý nghĩa nghiệp vụ                                                                       |
| ------------------------ | ------------------------------------------------------------------------------------------- |
| Customer → Household    | Một khách hàng có thể quản lý nhiều hộ gia đình                                  |
| Household → Device      | Một hộ gia đình có thể có nhiều thiết bị                                          |
| Customer → Booking      | Khách hàng là người tạo và theo dõi booking                                         |
| Device → Booking        | Thiết bị liên kết tùy chọn; không phải booking nào cũng cần thiết bị đã lưu |
| Provider → Offering     | Tổ chức cung cấp dịch vụ cụ thể                                                      |
| Provider → Technician   | Tổ chức quản lý đội ngũ kỹ thuật viên                                             |
| Booking → Allocation    | Booking có lịch/phân công kỹ thuật viên                                              |
| Booking → Work Update   | Ghi nhận tiến độ thực hiện                                                            |
| Booking → Evidence      | Lưu bằng chứng công việc                                                               |
| Booking → Quotation     | Lưu báo giá ban đầu hoặc báo giá điều chỉnh                                      |
| Order → Order Line      | Một đơn hàng gồm một hoặc nhiều dòng sản phẩm                                    |
| Order Line → Product    | Mỗi dòng tham chiếu sản phẩm cụ thể                                                  |
| Order → Payment Attempt | Một order có thể phát sinh các lần thử thanh toán                                   |
| Order Line → Warranty   | Bảo hành gắn với sản phẩm/dòng hàng theo điều kiện áp dụng                     |

**Nguyên tắc quan trọng:** Booking và Order là hai aggregate độc lập. Việc chọn lắp đặt trong giỏ hàng có thể tạo liên kết sang Booking, nhưng trạng thái thanh toán đơn hàng không được tự động đồng nghĩa với trạng thái hoàn thành dịch vụ.

---

# 2. Customer tìm dịch vụ và tạo Booking

## 2.1. Mục tiêu

Khách hàng có thể:

1. Tìm dịch vụ theo nhu cầu.
2. Chọn loại dịch vụ phù hợp.
3. Xem các tổ chức có khả năng cung cấp dịch vụ.
4. Chọn thời gian, địa chỉ và thiết bị nếu có.
5. Kiểm tra điều kiện đặt.
6. Tạo booking.
7. Theo dõi booking đến khi được tổ chức tiếp nhận.

Flow này phải hoạt động tốt kể cả khi khách không dùng AI, không có thiết bị liên kết, hoặc không biết chính xác nguyên nhân hư hỏng.

## 2.2. Sơ đồ flow chi tiết

### Activity Diagram (Swimlane)

```plantuml
@startuml Flow1_CreateBooking_Activity
skinparam shadowing false

|Customer|
start
:Mở ứng dụng & chọn Dịch vụ;
:N1: Chọn category;

|System / Backend|
:Lọc danh sách Service Offering đang hoạt động;

|Customer|
:N2: Chọn một Service Offering;

|System / Backend|
:Hiển thị phạm vi, giá, thời lượng, chính sách;

|Customer|
if (Khách có thiết bị đã lưu?) then (Có)
  :N3: Chọn Household / Device;
else (Không)
  :Tiếp tục không liên kết Device;
endif
:N4: Nhập mô tả vấn đề & ảnh;
:N5: Chọn địa chỉ phục vụ;

|System / Backend|
:N6: Kiểm tra Provider active, Offering active & Coverage;
if (Có Provider phục vụ địa chỉ?) then (Không)
  |Customer|
  :Xem thông báo chưa có nhà cung cấp;
  stop
else (Có)
  |Customer|
  :Chọn Provider;
  repeat
    :Chọn khung giờ mong muốn;
    |System / Backend|
    :N7: Preview Availability;
    if (Khung giờ preview khả dụng?) then (Có)
      |Customer|
      :N8: Xem lại thông tin, chính sách & xác nhận đặt;
      |System / Backend|
      if (Dịch vụ cần khảo sát / báo giá trước?) then (Có)
        :Đánh dấu cần báo giá trước (needsQuotation = true);
      endif
      :N9: Validate dữ liệu, idempotency & kiểm tra slot thật;
      if (Slot thật còn khả dụng?) then (Có)
        :Lưu Booking (REQUESTED);
        :N10: Phát sự kiện thông báo;
        fork
          |Customer|
          :Hiển thị Booking Detail;
        fork again
          |Organization|
          :Nhận Booking trong Organization Queue;
        end fork
        stop
      else (Xung đột slot)
        |Customer|
        :Nhận thông báo xung đột lịch;
      endif
    else (Không)
      |Customer|
      :Nhận thông báo khung giờ không khả dụng;
    endif
  repeat while (Chọn khung giờ khác?) is (Có) not (Không)
  stop
endif
@enduml
```

### Sequence Diagram – Kiểm tra điều kiện & tạo Booking (N6–N10)

```plantuml
@startuml Flow1_CreateBooking_Sequence
autonumber
skinparam shadowing false

actor "Customer" as Cust
participant "Web / Mobile App" as App
participant "Booking Service" as Booking
participant "Provider Service" as Provider
participant "Event / Outbox" as Broker
actor "Organization" as Org

Cust -> App : Chọn Offering, địa chỉ & thời gian
App -> Provider : N6/N7 Kiểm tra coverage & Preview Availability
Provider --> App : Danh sách Provider & trạng thái slot\n(Available / Unavailable / Unknown)

Cust -> App : N8 Xác nhận đặt dịch vụ (kèm Idempotency-Key)
App -> Booking : N9 POST /bookings (request + Idempotency-Key)
Booking -> Booking : Kiểm tra Idempotency-Key (chống tạo trùng)
Booking -> Provider : Xác minh Provider active, Offering active & slot thật

alt Trùng request (đã tạo trước đó)
  Booking --> App : Trả về Booking ID đã tồn tại
else Provider / Offering ngừng hoạt động hoặc xung đột slot
  Provider --> Booking : Conflict / Unavailable
  Booking --> App : 409 Conflict (yêu cầu chọn lại khung giờ / provider)
else Hợp lệ
  Booking -> Booking : Lưu Booking (REQUESTED) + Address / Device snapshot
  Booking -> Broker : N10 Phát sự kiện BookingCreated
  Booking --> App : 201 Created (Booking ID)
  Broker --> Org : Đẩy Booking mới vào Organization Queue
end
@enduml
```

## 2.3. Giải thích từng node

| Node                     | Actor    | Input                          | Xử lý                                                      | Output / điều kiện             |
| ------------------------ | -------- | ------------------------------ | ------------------------------------------------------------ | --------------------------------- |
| N1 – Chọn category     | Customer | Category                       | Lọc dịch vụ theo loại                                    | Danh sách offering               |
| N2 – Xem offering       | Customer | Service ID                     | Hiển thị phạm vi, giá, thời lượng, chính sách       | Offering detail                   |
| N3 – Chọn thiết bị   | Customer | Household ID, Device ID        | Kiểm tra quyền sở hữu và tính hợp lệ của thiết bị | Device snapshot hoặc bỏ qua     |
| N4 – Mô tả yêu cầu  | Customer | Nội dung, ảnh                | Kiểm tra nội dung và file                                 | Service request data              |
| N5 – Chọn địa chỉ   | Customer | Address                        | Kiểm tra địa chỉ và khu vực                            | Service location                  |
| N6 – Kiểm tra Provider | System   | Offering, địa chỉ           | Kiểm tra provider active, offering active, coverage         | Danh sách provider phù hợp     |
| N7 – Kiểm tra lịch    | System   | Provider, offering, thời gian | Preview availability                                         | Available / unavailable / unknown |
| N8 – Xác nhận         | Customer | Các thông tin booking        | Kiểm tra lại điều kiện và giá                         | Booking request                   |
| N9 – Tạo booking       | System   | Booking request                | Kiểm tra dữ liệu, chống tạo trùng, lưu booking        | Booking ID                        |
| N10 – Thông báo       | System   | Booking ID                     | Phát sự kiện cho tổ chức                                | Organization nhận việc          |

**Điều kiện bắt buộc trước khi tạo booking**

- Người dùng đã đăng nhập và có quyền Customer.
- Offering tồn tại và đang hoạt động.
- Provider còn hoạt động và đủ điều kiện cung cấp category đó.
- Địa chỉ thuộc phạm vi phục vụ.
- Khung giờ hợp lệ theo availability preview.
- Các thông tin bắt buộc theo loại dịch vụ đã có.
- Nếu booking liên kết thiết bị thì thiết bị phải thuộc quyền truy cập hợp lệ của khách.
- Nếu không có thiết bị thì chỉ được tiếp tục khi loại dịch vụ cho phép.

**Một điểm cần chú ý:** Availability preview không phải là cam kết giữ lịch. Khi booking được tạo hoặc phân công, backend vẫn phải kiểm tra và cấp phát lịch thật. Nếu lịch đã bị người khác lấy trước thì cần trả kết quả xung đột và yêu cầu khách chọn lại.

## 2.4. Trạng thái Booking

Code hiện tại có enum `BookingStatus` gồm:

```text
REQUESTED
ASSIGNED
IN_PROGRESS
WAITING_FOR_PARTS
CUSTOMER_NO_SHOW
COMPLETED_PENDING_ACCEPTANCE
REVISION_REQUESTED
DISPUTED
CLOSED_UNRESOLVED
COMPLETED
ACCEPTED
CANCELLED
```

Không nên coi tất cả trạng thái trên là một chuỗi tuyến tính. Chúng có nhánh rẽ và có trạng thái chờ.

```plantuml
@startuml Booking_StateMachine
skinparam shadowing false

[*] --> REQUESTED
REQUESTED --> ASSIGNED : Có phân công hợp lệ
REQUESTED --> CANCELLED : Hủy hợp lệ / Từ chối

ASSIGNED --> IN_PROGRESS : Kỹ thuật viên bắt đầu
ASSIGNED --> CANCELLED : Hủy theo chính sách
ASSIGNED --> CUSTOMER_NO_SHOW : Khách không có mặt và đủ điều kiện

CUSTOMER_NO_SHOW --> CLOSED_UNRESOLVED : Chốt no-show theo policy
CUSTOMER_NO_SHOW --> ASSIGNED : Lên lịch lại (nếu policy cho phép)

IN_PROGRESS --> WAITING_FOR_PARTS : Thiếu linh kiện
WAITING_FOR_PARTS --> IN_PROGRESS : Đã có linh kiện / tiếp tục
IN_PROGRESS --> COMPLETED_PENDING_ACCEPTANCE : Gửi hoàn thành

COMPLETED_PENDING_ACCEPTANCE --> ACCEPTED : Khách nghiệm thu
COMPLETED_PENDING_ACCEPTANCE --> ACCEPTED : Quá hạn nghiệm thu (auto-accept)
COMPLETED_PENDING_ACCEPTANCE --> REVISION_REQUESTED : Khách yêu cầu chỉnh sửa

REVISION_REQUESTED --> IN_PROGRESS : Bắt đầu làm lại
REVISION_REQUESTED --> DISPUTED : Không thống nhất / vượt giới hạn

DISPUTED --> ACCEPTED : Giải quyết chấp nhận
DISPUTED --> CLOSED_UNRESOLVED : Đóng không thống nhất

ACCEPTED --> COMPLETED : Hoàn tất quyết toán & đóng booking
CANCELLED --> [*]
COMPLETED --> [*]
CLOSED_UNRESOLVED --> [*]
@enduml
```

## 2.5. Kết quả Flow 1 cần đạt

Sau Flow 1, hệ thống phải có:

- Booking ID duy nhất.
- Customer ID.
- Provider ID.
- Service Offering ID.
- Địa chỉ snapshot.
- Device ID nếu có.
- Thời gian yêu cầu.
- Mô tả yêu cầu.
- Trạng thái ban đầu.
- Lịch sử tạo booking.
- Event hoặc cơ chế thông báo cho Organization.

**Điểm bàn giao:** Flow 1 kết thúc khi booking đã được ghi nhận và tổ chức có thể nhìn thấy yêu cầu trong hàng đợi. Việc tổ chức có nhận hay từ chối là Flow 3.

---

# 3. Organization tiếp nhận và điều phối Booking

## 3.1. Mục tiêu

Organization cần quản lý được toàn bộ booking phát sinh:

- Xem booking mới.
- Kiểm tra thông tin khách hàng và yêu cầu.
- Kiểm tra phạm vi dịch vụ và năng lực tổ chức.
- Tiếp nhận hoặc từ chối.
- Báo giá hoặc yêu cầu khảo sát khi cần.
- Chọn kỹ thuật viên phù hợp.
- Kiểm tra lịch kỹ thuật viên.
- Phân công, đổi người hoặc phân công lại.
- Theo dõi booking đang chờ kỹ thuật viên.

Đây là flow quan trọng nhất để chứng minh HomeCare là nền tảng điều phối dịch vụ, không chỉ là app đặt lịch.

## 3.2. Sơ đồ Flow

### Activity Diagram (Swimlane)

```plantuml
@startuml Flow3_OrgDispatch_Activity
skinparam shadowing false

|System / Backend|
start
:Booking REQUESTED được tạo;

|Organization|
:N1: Xem Booking mới trong Queue;
:N2: Triage yêu cầu, địa chỉ, thiết bị, ảnh;

|System / Backend|
:N3: Xác minh Provider, Coverage & Offering;

|Organization|
if (Đủ điều kiện cung cấp dịch vụ?) then (Không)
  :Từ chối / yêu cầu khách bổ sung;
  stop
else (Có)
  if (Cần khảo sát hoặc báo giá?) then (Có)
    :N4: Tạo báo giá (snapshot giá & phạm vi);
    |Customer|
    :N5: Xem báo giá;
    if (Chấp nhận báo giá?) then (Không)
      |Organization|
      :Đóng / hủy theo nhánh từ chối báo giá;
      stop
    endif
  endif

  repeat
    |System / Backend|
    :N6/N7: Tìm Candidate theo Specialty, Qualification & Schedule;
    if (Có Technician phù hợp?) then (Có)
      |Organization|
      :Chọn Technician từ danh sách hợp lệ;
      |System / Backend|
      :N8: Allocate Technician (khóa chống race condition);
      if (Allocation thành công?) then (Có)
        :Cập nhật Booking ASSIGNED & N9 gửi thông báo;
        |Technician|
        :Nhận thông báo phân công;
        if (Xác nhận nhận việc?) then (Có)
          :Bàn giao Flow 4;
          stop
        else (Từ chối / Timeout)
          |Organization|
          :N10: Giải phóng allocation cũ & điều phối lại;
        endif
      else (Xung đột lịch)
        |Organization|
        :Ghi nhận xung đột, chọn candidate khác;
      endif
    else (Không)
      |Organization|
      :Đề xuất khung giờ khác;
      |Customer|
      if (Đồng ý khung giờ mới?) then (Không)
        |Organization|
        :Hủy / từ chối booking;
        stop
      endif
    endif
  repeat while (Tiếp tục tìm / phân công lại?) is (Có) not (Không)
  |Organization|
  :Giữ trong hàng đợi xử lý thủ công;
  stop
endif
@enduml
```

### Sequence Diagram – Kiểm tra lịch, Allocation & Reassignment (N7–N10)

```plantuml
@startuml Flow3_Allocation_Sequence
autonumber
skinparam shadowing false

actor "Organization Staff" as Staff
participant "Booking Service" as Booking
participant "ProviderAllocationGrpcService" as Alloc
participant "AllocationPlanner" as Planner
participant "Notification / Broker" as Notify
actor "Technician" as Tech

Staff -> Booking : Chọn Technician để phân công
Booking -> Alloc : RequestAllocate(bookingId, techId, timeWindow)
Alloc -> Planner : Kiểm tra Schedule Window + Buffer + Xung đột (kèm lock)

alt Trùng lịch / Race condition
  Planner --> Alloc : SlotConflict
  Alloc --> Booking : AllocationFailed
  Booking --> Staff : Báo xung đột, gợi ý candidate khác
else Cấp phát thành công
  Planner --> Alloc : AllocationCreated (allocationId)
  Alloc --> Booking : AllocationSuccess
  Booking -> Booking : Chuyển trạng thái Booking -> ASSIGNED
  Booking -> Notify : N9 Phát sự kiện TechnicianAssigned
  Notify --> Tech : Gửi thông báo công việc
  note over Booking, Notify
    Nếu notification lỗi -> giữ trạng thái ASSIGNED & retry bất đồng bộ
  end note
end

opt N10 Reassignment (Technician từ chối / đổi người)
  Staff -> Booking : Yêu cầu Reassign sang Technician mới
  Booking -> Alloc : Reassign(oldAllocationId, newTechId, timeWindow)
  Alloc -> Planner : Cấp phát allocation mới & giải phóng allocation cũ
  Alloc --> Booking : ReassignSuccess
  Booking -> Notify : Thông báo Technician mới & hủy thông báo người cũ
end
@enduml
```

## 3.3. Các node nghiệp vụ

| Node                          | Actor              | Hành động                                | Business rule                                                           |
| ----------------------------- | ------------------ | ------------------------------------------- | ----------------------------------------------------------------------- |
| N1 – Booking Queue           | Organization Staff | Xem booking mới                            | Chỉ xem booking thuộc tổ chức có quyền                            |
| N2 – Triage                  | Organization Staff | Đọc mô tả, ảnh, thiết bị, địa chỉ | Không được tự sửa dữ liệu gốc của khách                      |
| N3 – Eligibility             | System             | Xác minh offering và provider             | Provider phải active, offering phải hợp lệ                          |
| N4 – Quotation               | Organization       | Tạo báo giá                              | Giá và phạm vi phải được lưu thành snapshot                    |
| N5 – Customer Approval       | Customer           | Chấp nhận/từ chối báo giá             | Không tự động xem là chấp nhận nếu khách chưa xác nhận      |
| N6 – Candidate Search        | System             | Tìm kỹ thuật viên                       | Theo specialty, qualification, khu vực                                 |
| N7 – Schedule Check          | System             | Kiểm tra lịch                             | Không trùng lịch, phải tính buffer                                 |
| N8 – Allocation              | System             | Cấp phát lịch                            | Phải có cơ chế chống race condition                                |
| N9 – Assignment Notification | System             | Gửi thông báo                            | Không được làm mất trạng thái phân công khi notification lỗi |
| N10 – Reassignment           | Organization       | Chọn lại kỹ thuật viên                 | Phải giải phóng allocation cũ đúng cách                          |

## 3.4. Logic chọn kỹ thuật viên

Không nên chọn kỹ thuật viên chỉ dựa trên việc họ có specialty phù hợp.

Thứ tự kiểm tra nên là:

```plantuml
@startuml Flow3_CandidateSelection_Activity
skinparam shadowing false

start
:Lấy danh sách Technician thuộc Provider;

while (Còn Technician chưa kiểm tra?) is (Có)
  :Lấy Technician kế tiếp;
  if (Technician active?) then (Không)
    :Loại (Không hoạt động);
  elseif (Có Specialty phù hợp?) then (Không)
    :Loại (Sai chuyên môn);
  elseif (Qualification còn hiệu lực?) then (Không)
    :Loại (Thiếu / hết hạn chứng chỉ);
  elseif (Phục vụ khu vực này?) then (Không)
    :Loại (Ngoài khu vực);
  elseif (Có Schedule Window phù hợp?) then (Không)
    :Loại (Ngoài lịch làm việc);
  elseif (Không xung đột Allocation — đã tính buffer?) then (Không)
    :Loại (Trùng lịch);
  else (Đạt tất cả tiêu chí)
    :Thêm vào danh sách Candidate hợp lệ;
  endif
endwhile (Hết danh sách)

if (Danh sách Candidate hợp lệ có rỗng?) then (Không)
  :Trả về danh sách Candidate hợp lệ;
else (Có)
  :Không tìm thấy Candidate phù hợp;
endif
stop
@enduml
```

**Các yếu tố cần xét khi phân công**

1. Trạng thái hoạt động của kỹ thuật viên.
2. Chuyên môn phù hợp với category/service.
3. Chứng chỉ hoặc qualification nếu category yêu cầu.
4. Khu vực phục vụ.
5. Schedule Window.
6. Technician Allocation hiện có.
7. Thời lượng công việc.
8. Buffer chuẩn bị, di chuyển và dọn dẹp.
9. Khả năng điều chỉnh lịch những công việc khác nếu hệ thống hỗ trợ replan.

Trong code hiện tại, `AllocationPlanner` đã có logic buffer và tính khoảng thời gian hiệu lực; `ProviderAllocationGrpcService` cung cấp các operation liên quan đến availability, allocation và reassign. Đây là các thành phần nên tiếp tục sử dụng, không nên viết lại một bộ scheduling khác.

## 3.5. Các nhánh ngoại lệ

| Tình huống                          | Cách xử lý                                               |
| ------------------------------------- | ----------------------------------------------------------- |
| Provider không đủ điều kiện     | Không cho nhận booking; hiển thị lý do                 |
| Offering ngừng hoạt động          | Không tiếp tục phân công                               |
| Không có kỹ thuật viên phù hợp | Đưa vào hàng đợi xử lý, đề xuất thời gian khác |
| Technician không nhận việc         | Reassign hoặc xử lý theo timeout policy                  |
| Lịch bị xung đột                  | Không tạo allocation; thử candidate khác                |
| Notification lỗi                     | Giữ trạng thái nghiệp vụ; retry thông báo            |
| Khách chưa chấp nhận báo giá    | Booking chưa được chuyển sang bước thi công         |
| Khách hủy                           | Giải phóng allocation nếu đã cấp phát                |

**Kết quả Flow 3:** Booking đã được phân công hợp lệ, Technician nhận được thông tin công việc và có thể bắt đầu Flow 4.

---

# 4. Flow 4 – Technician thực hiện dịch vụ

## 4.1. Mục tiêu

Đây là flow biến một booking trên hệ thống thành công việc thực tế tại nhà khách hàng.

Kỹ thuật viên phải có khả năng:

- Xem danh sách công việc.
- Xem chi tiết địa chỉ và yêu cầu.
- Xác nhận nhận việc.
- Bắt đầu công việc.
- Ghi nhận tình trạng thực tế.
- Tải ảnh bằng chứng.
- Báo thiếu linh kiện.
- Tiếp tục sau khi có linh kiện.
- Gửi báo cáo hoàn thành.
- Chờ khách nghiệm thu.
- Xử lý yêu cầu chỉnh sửa hoặc tranh chấp.

## 4.2. Sơ đồ thực hiện (Activity Diagram – Swimlane)

```plantuml
@startuml Flow4_TechExecution_Activity
skinparam shadowing false

|Technician|
start
:N1/N2: Mở Dashboard & xem Job Detail;

if (Thông tin hợp lệ & có thể thực hiện?) then (Không)
  |Organization|
  :Tiếp nhận báo cáo sai lệch / điều chỉnh;
  stop
endif

|Technician|
:N3: Xác nhận & di chuyển đến địa điểm;

if (Customer có mặt?) then (Không)
  :Ghi nhận No-show (kèm bằng chứng theo điều kiện);
  |System / Backend|
  :Chuyển CUSTOMER_NO_SHOW & xử lý theo policy;
  stop
endif

|Technician|
:N4: Bắt đầu công việc;

|System / Backend|
:Cập nhật Booking IN_PROGRESS;

repeat
  |Technician|
  :N5/N6: Kiểm tra thực tế, tạo Work Update & upload Evidence;

  if (Có cần linh kiện?) then (Có)
    :N7: Tạo Parts Request;
    |System / Backend|
    :N8: Chuyển WAITING_FOR_PARTS & giải phóng allocation;
    |Organization|
    :Duyệt & chuẩn bị linh kiện;
    while (Đã có linh kiện?) is (Chưa)
      :Chờ cung cấp linh kiện;
    endwhile (Đã có)
    |Technician|
    :N9: Resume công việc;
  endif

  |Technician|
  :Tiếp tục sửa chữa & kiểm tra kết quả;
  :N10: Tạo Completion Summary, đính kèm Evidence & Submit;

  |System / Backend|
  :Chuyển COMPLETED_PENDING_ACCEPTANCE & thông báo Customer;

  |Customer|
  if (N11: Phản hồi nghiệm thu?) then (Chấp nhận / Auto-accept)
    |System / Backend|
    :Chuyển ACCEPTED -> COMPLETED;
    stop
  else (N12: Yêu cầu chỉnh sửa)
    |System / Backend|
    :Chuyển REVISION_REQUESTED;
    |Customer|
    if (Trong giới hạn revision & thống nhất phương án?) then (Không)
      |System / Backend|
      :N13: Mở DISPUTED;
      |Organization|
      :Tham gia giải quyết tranh chấp;
      stop
    endif
  endif
repeat while (Bắt đầu làm lại (Revision)?) is (Có)
stop
@enduml
```

## 4.3. Chi tiết từng node

| Node                       | Actor                   | Hành động                          | Điều kiện                                                   |
| -------------------------- | ----------------------- | ------------------------------------- | -------------------------------------------------------------- |
| N1 – Job Dashboard        | Technician              | Xem việc được giao                | Technician thuộc Provider tương ứng                        |
| N2 – Job Detail           | Technician              | Xem yêu cầu, địa chỉ, thời gian | Chỉ xem booking được phân công hoặc được cấp quyền |
| N3 – Confirm Work         | Technician              | Xác nhận có thể thực hiện       | Booking đang ở trạng thái phù hợp                        |
| N4 – Start Work           | Technician              | Bắt đầu công việc                | Booking được phân công hợp lệ                           |
| N5 – Work Update          | Technician              | Ghi chú tình trạng                 | Phải thuộc booking được giao                              |
| N6 – Evidence Upload      | Technician              | Upload ảnh                           | Loại file hợp lệ, giới hạn dung lượng                   |
| N7 – Parts Request        | Technician              | Yêu cầu linh kiện                  | Chỉ khi thực sự cần vật tư                               |
| N8 – Waiting for Parts    | System                  | Tạm dừng công việc                | Giải phóng allocation theo policy                            |
| N9 – Resume Work          | Technician/Organization | Tiếp tục                            | Đã đáp ứng điều kiện linh kiện                        |
| N10 – Completion          | Technician              | Gửi kết quả                        | Có summary và evidence theo policy                           |
| N11 – Customer Acceptance | Customer                | Nghiệm thu                           | Booking đang chờ nghiệm thu                                 |
| N12 – Revision            | Customer                | Yêu cầu làm lại                   | Có lý do; giới hạn số lần                                |
| N13 – Dispute             | Customer/Organization   | Mở tranh chấp                       | Không thống nhất hoặc vượt điều kiện xử lý          |

## 4.4. Quy tắc Evidence và Completion

Đây là phần rất quan trọng. Không nên cho kỹ thuật viên nhấn “Hoàn thành” rồi chuyển thẳng sang `COMPLETED`.

### Sequence Diagram – Upload Evidence & Submit Completion

```plantuml
@startuml Flow4_EvidenceCompletion_Sequence
autonumber
skinparam shadowing false

actor "Technician" as Tech
participant "Mobile / Web App" as App
participant "Booking Service" as Booking
participant "Media Storage" as Storage
database "Booking DB" as DB
participant "Notification / Broker" as Notify
actor "Customer" as Cust

Tech -> App : Chọn ảnh bằng chứng (JPEG / PNG / WebP, <= 5 MB)
App -> Booking : Upload Evidence
Booking -> Booking : Validate định dạng, dung lượng & trạng thái Booking

alt File hoặc trạng thái không hợp lệ
  Booking --> App : Trả lỗi & yêu cầu chọn lại
else Hợp lệ
  note over Booking, Storage
    Upload media ngoài DB transaction để tránh giữ lock
  end note
  Booking -> Storage : Lưu Media Object
  Storage --> Booking : Trả về Object key / URL
  Booking -> DB : Lưu WorkEvidence metadata
  alt Lưu metadata thất bại
    Booking --> Storage : Xử lý / dọn object mồ côi
    Booking --> App : Báo lỗi lưu bằng chứng
  else Thành công
    Booking --> App : Xác nhận upload thành công
  end
end

Tech -> App : Ghi Work Update & nhấn Submit Completion
App -> Booking : Submit Completion + Summary

alt Thiếu dữ liệu hoàn thành bắt buộc
  Booking --> App : Trả lỗi và yêu cầu bổ sung
else Đủ dữ liệu
  Booking -> DB : Chuyển COMPLETED_PENDING_ACCEPTANCE
  Booking -> Notify : Phát thông báo hoàn thành cho Customer
  Notify -> Cust : Gửi thông báo nghiệm thu
  alt Thông báo gửi thành công
    Notify --> Booking : Delivery confirmed (timestamp)
    Booking -> DB : Ghi mốc gửi & tính hạn auto-accept (Asia/Ho_Chi_Minh)
  else Thông báo gửi lỗi
    Notify --> Booking : Delivery failed -> Retry (chưa khởi động auto-accept)
  end
end
@enduml
```

Code hiện tại có một số rule quan trọng:

- Evidence upload hỗ trợ JPEG/JPG, PNG và WebP; giới hạn file 5 MB.
- Upload media được thực hiện trước khi lưu metadata, tránh giữ DB transaction/lock trong lúc gọi storage.
- Booking phải ở trạng thái được phép upload evidence.
- Khi submit completion, booking đi vào `COMPLETED_PENDING_ACCEPTANCE`.
- Khi thông báo hoàn thành được xác nhận gửi thành công, hệ thống ghi nhận thời điểm gửi và mốc auto-accept.
- Customer có thể chấp nhận hoặc yêu cầu chỉnh sửa.
- Revision có giới hạn; khi vượt giới hạn hoặc không thống nhất, có thể mở Dispute.

Một chi tiết đáng giữ: `BookingAcceptanceService` tính thời hạn auto-accept dựa trên ngày thông báo theo múi giờ `Asia/Ho_Chi_Minh`. Đây là rule nghiệp vụ, không nên tự tính lại ở frontend.

## 4.5. Luồng thiếu linh kiện

Không nên xem thiếu linh kiện là lỗi hoàn thành booking.

```plantuml
@startuml Flow4_PartsRequest_Activity
skinparam shadowing false

|Technician|
start
:Đang thi công IN_PROGRESS;
:Phát hiện thiếu linh kiện;
:Tạo Parts Request;

|Organization|
:Xem yêu cầu linh kiện;
if (Chấp nhận cung cấp linh kiện?) then (Không)
  :Từ chối / đề xuất phương án khác;
  stop
else (Có)
  :Chấp nhận Parts Request & chuẩn bị linh kiện;

  |System / Allocation|
  :Chuyển Booking -> WAITING_FOR_PARTS;
  :Giải phóng Technician Allocation theo policy;

  |Organization|
  :Xác nhận đã có linh kiện;

  |System / Allocation|
  :Cấp phát lại lịch / Allocation tiếp tục;
  :Chuyển Booking -> IN_PROGRESS;

  |Technician|
  :Resume thi công & hoàn thành công việc;
  stop
endif
@enduml
```

**Lưu ý:** `BookingPartsService`, `BookingPartsRequest` và `BookingPartsUsage` đã tồn tại trong codebase. Vì vậy, không cần thiết kế một module inventory mới chỉ để xử lý parts request của booking. Tuy nhiên, Parts Request trong thi công và Order mua hàng của Commerce vẫn là hai nghiệp vụ khác nhau.

## 4.6. Kết quả Flow 4

- Booking có Work Updates.
- Có Evidence liên kết với booking.
- Có completion summary.
- Customer được thông báo.
- Booking được nghiệm thu hoặc đi vào revision/dispute.
- Sau khi được chấp nhận, booking hoàn tất và có thể mở điều kiện đánh giá.

---

# 5. Flow 5 – Commerce: Mua sản phẩm, linh kiện và lắp đặt

## 5.1. Mục tiêu

Commerce không chỉ là một trang bán sản phẩm. Nó cần giải quyết được vòng đời mua hàng:

1. Tìm kiếm sản phẩm.
2. Kiểm tra thông tin và tình trạng tồn kho.
3. Kiểm tra sản phẩm có tương thích với thiết bị không.
4. Thêm vào giỏ hàng.
5. Chọn có hoặc không có dịch vụ lắp đặt.
6. Xác nhận địa chỉ và giá.
7. Tạo đơn hàng.
8. Thanh toán.
9. Merchant xử lý đơn.
10. Giao hàng và xác nhận.
11. Đổi trả, hoàn tiền hoặc bảo hành khi có vấn đề.

## 5.2. Sơ đồ Flow 5

### 5.2.1. Luồng Mua hàng, Lắp đặt và Thanh toán (Activity Diagram – Swimlane)

```plantuml
@startuml Flow5_PurchaseCheckout_Activity
skinparam shadowing false

|Customer|
start
:Mở cửa hàng & N1 tìm kiếm / lọc sản phẩm;
:N2: Xem Product Detail;

|System / Commerce|
if (Sản phẩm là linh kiện?) then (Có)
  :N3: Kiểm tra tương thích với Device;
  if (Tương thích?) then (Không / Unknown)
    |Customer|
    :Xem cảnh báo không tương thích / không rõ;
  endif
endif

|Customer|
:Chọn số lượng & N4 thêm vào Cart;

if (Có chọn dịch vụ lắp đặt?) then (Có)
  :N5: Chọn Installation Offering;
  |System / Commerce|
  :Kiểm tra Merchant / Offering / Eligibility;
endif

|Customer|
repeat
  :Chọn địa chỉ giao hàng & nhấn Checkout;
  |System / Commerce|
  :N6: Validate Cart version, tồn kho & giá backend;
  if (Đơn hàng hợp lệ?) then (Không)
    |Customer|
    :Điều chỉnh giỏ hàng;
  else (Có)
    |System / Commerce|
    :N7: Reserve Inventory & Create Order (AWAITING_PAYMENT);
    repeat
      :N8: Create Payment Attempt;
      |Customer|
      :Thực hiện thanh toán;
      |Payment Gateway|
      if (Kết quả thanh toán được xác nhận thành công?) then (Có)
        |System / Commerce|
        :Cập nhật Order -> CONFIRMED;
        if (Đơn có kèm Installation?) then (Có)
          :Phát sự kiện tạo / kích hoạt Installation Booking;
        endif
        :Chuyển sang luồng Fulfillment (Mục 5.2.2);
        stop
      else (Timeout / Chưa rõ / Thất bại)
        :Xác minh lại trạng thái giao dịch / cho phép retry;
      endif
    repeat while (Thử thanh toán lại?) is (Có) not (Hết hạn / Hủy)
    |System / Commerce|
    :Hủy đơn (CANCELLED) & giải phóng tồn kho;
    stop
  endif
repeat while (Thử checkout lại?) is (Có) not (Hủy)
stop
@enduml
```

### 5.2.2. Luồng Xử lý đơn, Giao hàng và Hậu mãi (Activity Diagram – Swimlane)

```plantuml
@startuml Flow5_FulfillmentPostSale_Activity
skinparam shadowing false

|Merchant|
start
:N9: Tiếp nhận đơn CONFIRMED & đóng gói;

repeat
  |Delivery / Fulfillment|
  :N10: Giao hàng đến địa chỉ khách;
  if (Giao hàng thành công?) then (Có)
    |System / Commerce|
    :Cập nhật Order -> DELIVERED;
    :Mở điều kiện Review & kích hoạt Warranty snapshot;
    |Customer|
    if (Phát sinh nhu cầu hậu mãi?) then (Không / Chỉ đánh giá)
      :Đánh giá sản phẩm (Review);
      stop
    elseif (Đổi trả / Hoàn tiền) then (Có)
      :N11: Tạo Return Request (Xem mục 5.7);
      stop
    else (Bảo hành)
      :N12: Tạo Yêu cầu Bảo hành (Xem mục 5.7);
      stop
    endif
  else (Giao thất bại)
    |Merchant|
    :Xử lý sự cố giao hàng;
  endif
repeat while (Sắp xếp giao lại?) is (Có) not (Hủy theo policy)

|System / Commerce|
:Xử lý hủy / hoàn tiền theo chính sách giao thất bại;
stop
@enduml
```

## 5.3. Chi tiết các node

| Node                       | Actor             | Hành động               | Điều kiện / kết quả                              |
| -------------------------- | ----------------- | -------------------------- | ----------------------------------------------------- |
| N1 – Product Discovery    | Customer          | Tìm kiếm và lọc        | Theo category, merchant, giá, stock                  |
| N2 – Product Detail       | Customer          | Xem sản phẩm             | Giá, hình ảnh, mô tả, merchant, tồn kho         |
| N3 – Compatibility        | System            | Kiểm tra tương thích   | Thiết bị, model, brand, compatibility data          |
| N4 – Cart                 | Customer          | Thêm/sửa/xóa sản phẩm | Kiểm tra số lượng và phiên bản giỏ hàng      |
| N5 – Installation         | Customer          | Chọn lắp đặt           | Offering phải hợp lệ và thuộc merchant phù hợp |
| N6 – Checkout Validation  | System            | Kiểm tra đơn            | Giá, tồn kho, merchant, địa chỉ, installation    |
| N7 – Create Order         | System            | Tạo order                 | Snapshot thông tin sản phẩm và giá               |
| N8 – Payment              | Customer/Payment  | Thanh toán                | Tạo Payment Attempt, xác minh kết quả             |
| N9 – Merchant Fulfillment | Merchant          | Xử lý đơn              | Chỉ xử lý đơn ở trạng thái phù hợp          |
| N10 – Delivery            | Merchant/Delivery | Giao hàng                 | Cập nhật kết quả giao hàng                       |
| N11 – Return              | Customer/Merchant | Yêu cầu đổi trả       | Kiểm tra thời hạn và điều kiện                 |
| N12 – Warranty            | Customer/Merchant | Yêu cầu bảo hành       | Kiểm tra quyền lợi và bằng chứng                |

## 5.4. Trạng thái Order

Code hiện tại có enum:

```text
AWAITING_PAYMENT
CONFIRMED
DELIVERED
CANCELLED
```

Không nên thêm quá nhiều trạng thái order nếu các trạng thái hiện tại cùng với Payment Attempt, Fulfillment/Return entities đã đủ diễn tả nghiệp vụ.

### Vòng đời `OrderStatus`

```plantuml
@startuml Order_StateMachine
skinparam shadowing false

[*] --> AWAITING_PAYMENT
AWAITING_PAYMENT --> CONFIRMED : Payment được xác minh
AWAITING_PAYMENT --> CANCELLED : Hết hạn / hủy hợp lệ
CONFIRMED --> DELIVERED : Giao hàng thành công
CONFIRMED --> CANCELLED : Hủy theo policy
DELIVERED --> [*]
CANCELLED --> [*]
@enduml
```

### Vòng đời `PaymentAttempt` (tách biệt với Order)

```plantuml
@startuml PaymentAttempt_StateMachine
skinparam shadowing false

[*] --> INITIATED
INITIATED --> PENDING_VERIFICATION : Timeout / Chưa nhận callback
INITIATED --> SUCCEEDED : Callback hợp lệ xác nhận thành công
INITIATED --> FAILED : Gateway từ chối / khách hủy
INITIATED --> EXPIRED : Quá hạn thanh toán

PENDING_VERIFICATION --> SUCCEEDED : Truy vấn gateway xác nhận thành công
PENDING_VERIFICATION --> FAILED : Truy vấn gateway xác nhận thất bại
PENDING_VERIFICATION --> EXPIRED : Quá thời hạn đối soát

SUCCEEDED --> [*]
FAILED --> [*]
EXPIRED --> [*]
@enduml
```

Payment Attempt là vòng đời riêng. Không nên đồng nhất trạng thái Payment Attempt với Order Status.

**Ví dụ:**

- Order đang `AWAITING_PAYMENT`.
- Khách tạo Payment Attempt.
- Gateway trả kết quả chưa rõ hoặc timeout.
- Hệ thống phải xác minh lại trạng thái giao dịch.
- Chỉ khi kết quả được xác nhận mới chuyển order sang `CONFIRMED`.

Không được coi timeout là thanh toán thất bại, và cũng không được coi redirect thành công từ trình duyệt là bằng chứng duy nhất của thanh toán thành công.

## 5.5. Cart và Checkout

Cart cần quản lý:

- Customer sở hữu cart.
- Product và quantity.
- Merchant.
- Cart version.
- Installation selection nếu có.
- Các điều kiện xung đột merchant hoặc sản phẩm.

Code hiện tại có `CartController` với các thao tác:

- Lấy cart.
- Thêm item.
- Cập nhật item.
- Xóa item.
- Xóa toàn bộ cart.
- Chọn installation.
- Xóa installation.

Có `ETag`/version để tránh cập nhật đồng thời gây ghi đè dữ liệu.

### Sequence Diagram – Điều kiện Checkout

```plantuml
@startuml Flow5_Checkout_Sequence
autonumber
skinparam shadowing false

actor "Customer" as Cust
participant "Cart / Checkout Service" as CartAPI
participant "Product & Inventory Service" as Catalog
participant "Provider Service" as Provider
database "Order DB" as OrderDB
participant "Payment Gateway" as Gateway

Cust -> CartAPI : Checkout (If-Match: ETag/version, address)
CartAPI -> CartAPI : Validate Cart Version (ETag)

alt Cart đã thay đổi (ETag không khớp)
  CartAPI --> Cust : 412 Precondition Failed (tải lại giỏ hàng)
else Cart hợp lệ
  CartAPI -> Catalog : Validate Product active, Merchant active & giá backend
  opt Có chọn Installation
    CartAPI -> Provider : Validate Installation Offering & quan hệ Product-Installation
  end

  alt Sản phẩm / Offering / Địa chỉ không hợp lệ
    CartAPI --> Cust : 422 Unprocessable Entity (yêu cầu điều chỉnh cart)
  else Tất cả hợp lệ
    CartAPI -> Catalog : Reserve Inventory (trong transaction / lock phù hợp)
    alt Hết hàng / Reservation thất bại
      Catalog --> CartAPI : OutOfStock
      CartAPI --> Cust : 409 Conflict (hết hàng / thay đổi số lượng)
    else Giữ tồn kho thành công
      CartAPI -> OrderDB : Tính giá cuối từ backend & tạo Order (AWAITING_PAYMENT) + OrderLines
      CartAPI -> Gateway : Tạo Payment Attempt
      alt Tạo Payment Attempt lỗi
        CartAPI -> Catalog : Release Inventory Reservation
        CartAPI -> OrderDB : Rollback / đánh dấu hủy attempt
        CartAPI --> Cust : Báo lỗi khởi tạo thanh toán
      else Thành công
        Gateway --> CartAPI : Payment URL / Session
        CartAPI --> Cust : Trả về Checkout Result (Order ID + Payment URL)
      end
    end
  end
end
@enduml
```

**Một số điểm cần giữ:**

- Giá checkout phải lấy từ backend, không tin giá do client gửi lên.
- Tồn kho phải được kiểm tra và reserve theo transaction/locking phù hợp.
- Cart có thể thay đổi giữa lúc khách xem và lúc checkout; phải kiểm tra version.
- Sản phẩm và dịch vụ lắp đặt phải có quan hệ hợp lệ.
- Nếu merchant không hỗ trợ lắp đặt cho sản phẩm đó, không được tạo liên kết lắp đặt chỉ vì khách đã chọn một offering bất kỳ.

## 5.6. Liên kết Commerce với Service Booking

Đây là quan hệ cần mô tả rõ nhất để tránh lỗi thiết kế sau này.

```plantuml
@startuml Flow5_CommerceBookingLink_Sequence
autonumber
skinparam shadowing false

actor "Customer" as Cust
participant "Commerce Service" as Commerce
participant "Provider Service" as Provider
participant "Payment Gateway" as Gateway
participant "Event / Outbox" as Broker
participant "Booking Service" as Booking

Cust -> Commerce : Chọn Product + Installation & Checkout
Commerce -> Provider : Kiểm tra Offering hợp lệ & tương thích Product
Provider --> Commerce : Hợp lệ
Commerce -> Commerce : Tạo Order (AWAITING_PAYMENT) & Payment Attempt
Gateway --> Commerce : Callback / Webhook kết quả thanh toán
Commerce -> Commerce : Xác minh chữ ký & trạng thái giao dịch (idempotent)

alt Thanh toán được xác nhận
  Commerce -> Commerce : Order -> CONFIRMED
  par Vòng đời giao hàng (Commerce)
    Commerce -> Commerce : Merchant xử lý & giao hàng -> DELIVERED
  else Vòng đời lắp đặt (Booking)
    Commerce -> Broker : Phát sự kiện OrderPaidWithInstallation
    Broker -> Booking : Tạo / liên kết Installation Booking (REQUESTED)
    Booking --> Cust : Hiển thị Booking ID liên kết Order
    note over Booking
      Organization nhận việc -> Technician lắp đặt -> Booking COMPLETED
    end note
  end
else Timeout / Chưa rõ kết quả
  Commerce -> Gateway : Truy vấn lại trạng thái giao dịch
  note right of Commerce
    Không tự coi timeout là thành công hay thất bại
  end note
else Thanh toán thất bại / Đơn bị hủy
  Commerce -> Commerce : Order -> CANCELLED & giải phóng tồn kho
  opt Đã tạo booking chờ thanh toán trước đó
    Commerce -> Broker : Phát sự kiện OrderCancelled
    Broker -> Booking : Hủy booking liên kết & giải phóng lịch theo policy
  end
end
@enduml
```

**Phân định trách nhiệm:**

| Dữ liệu                           | Domain sở hữu                           |
| ----------------------------------- | ----------------------------------------- |
| Product, price, merchant, inventory | Commerce                                  |
| Cart và checkout                   | Commerce                                  |
| Order và Order Line                | Commerce                                  |
| Payment Attempt                     | Commerce                                  |
| Giao hàng và đổi trả           | Commerce                                  |
| Service Offering                    | Provider                                  |
| Installation Booking                | Booking                                   |
| Technician Allocation               | Provider                                  |
| Work Update và Work Evidence       | Booking                                   |
| Nghiệm thu dịch vụ               | Booking                                   |
| Product Warranty                    | Commerce/Household tùy loại bảo hành  |
| Service Warranty / workmanship      | Booking/Household theo contract hiện có |

**Cần xác định rõ một vấn đề:** tạo Booking lắp đặt ở thời điểm nào?

Khuyến nghị về nghiệp vụ là tạo hoặc kích hoạt booking sau khi đơn hàng đã được xác nhận thanh toán hoặc được chấp nhận theo phương thức COD. Nhưng nếu tạo booking trước khi thanh toán, phải có trạng thái liên kết chờ thanh toán và cơ chế hủy/giải phóng lịch khi đơn bị hủy. Không nên để booking thi công được phân công như một công việc chắc chắn khi order chưa được xác nhận.

## 5.7. Return, Refund và Warranty

Đây là các flow hậu mãi, không nên xử lý bằng cách chỉ đổi Order Status thành `CANCELLED`.

### Luồng Đổi trả & Hoàn tiền (Activity Diagram – Swimlane)

```plantuml
@startuml Flow5_ReturnRefund_Activity
skinparam shadowing false

|Customer|
start
:Order đã DELIVERED;
:Gửi Return Request + bằng chứng;

|System|
:Kiểm tra thời hạn & điều kiện đổi trả;
if (Đủ điều kiện?) then (Không)
  :Từ chối & nêu rõ lý do;
  stop
else (Có)
  |Merchant|
  :Nhận Return Request;
  |Customer|
  :Gửi trả lại hàng;
  |Merchant|
  :Kiểm tra tình trạng hàng trả;
  if (Chấp nhận đổi trả?) then (Không)
    |Payment / Admin|
    :Đề xuất giải pháp / mở Dispute;
    stop
  else (Có)
    |Merchant|
    :Xác nhận nhận hàng & Resolve Return;
    |Payment / Admin|
    :Thực hiện Refund hoặc Exchange;
    |System|
    :Đóng Return Request;
    stop
  endif
endif
@enduml
```

### Luồng Bảo hành (Activity Diagram – Swimlane)

```plantuml
@startuml Flow5_Warranty_Activity
skinparam shadowing false

|Customer|
start
:Chọn sản phẩm / thiết bị cần bảo hành;

|System|
:Kiểm tra Order Line / Warranty Snapshot & thời hạn;
if (Còn hiệu lực bảo hành?) then (Không)
  :Từ chối & nêu rõ lý do hết hạn / ngoài phạm vi;
  stop
else (Có)
  |Customer|
  :Gửi mô tả lỗi & bằng chứng;

  repeat
    |Merchant / Bộ phận thẩm quyền|
    :Xác minh hồ sơ bảo hành;
    if (Kết quả xác minh?) then (Từ chối)
      |System|
      :Từ chối & nêu rõ lý do;
      stop
    elseif (Cần bổ sung thông tin) then (Có)
      |Customer|
      :Bổ sung thông tin / bằng chứng;
    else (Chấp nhận)
      |Merchant / Bộ phận thẩm quyền|
      if (Cần sửa chữa tại nhà?) then (Có)
        |Booking Service|
        :Tạo Warranty Booking mới\n(không tái sử dụng booking lắp đặt cũ);
      else (Không)
        |Merchant / Bộ phận thẩm quyền|
        :Xử lý đổi mới / sửa tại trung tâm;
      endif
      |System|
      :Lưu lịch sử bảo hành độc lập;
      stop
    endif
  repeat while (Chờ xác minh lại?) is (Có)
  stop
endif
@enduml
```

**Đối với bảo hành:**

- Xác định sản phẩm hoặc thiết bị được bảo hành.
- Kiểm tra thời gian và điều kiện bảo hành.
- Kiểm tra hóa đơn/order line hoặc warranty snapshot.
- Khách gửi mô tả và bằng chứng.
- Merchant hoặc bộ phận có thẩm quyền xác minh.
- Chấp nhận, từ chối hoặc yêu cầu bổ sung.
- Nếu phải sửa chữa tại nhà, có thể tạo một Booking bảo hành riêng.

Không nên tái sử dụng booking lắp đặt ban đầu cho một yêu cầu sửa chữa/bảo hành phát sinh sau đó. Hai công việc có thể liên quan cùng một thiết bị và cùng một Order, nhưng phải có lịch sử xử lý độc lập.

---

# 6. Các điểm có thể đưa AI vào sau này

Phần này rất quan trọng: ta không thiết kế business flow theo AI. Ta hoàn thiện business flow trước, sau đó xem AI có thể thay thế hoặc hỗ trợ node nào.

**Nguyên tắc là:**

- AI có thể thay thế thao tác tìm kiếm, phân loại, tổng hợp, đề xuất và hỗ trợ ra quyết định.
- AI không thay thế nguồn dữ liệu chính thức của Backend.
- AI không tự quyết định các hành động có tác động tài chính hoặc trạng thái nghiệp vụ quan trọng.
- Các thao tác xác nhận, thanh toán, phân công, nghiệm thu, refund vẫn cần business rule và authorization.

## 6.1. Bản đồ AI thay thế/hỗ trợ từng node

Đây là định hướng mở rộng, chưa phải chức năng đã triển khai hoặc cam kết AI sẽ thay thế hoàn toàn.

| Flow / Node                | Hiện tại                      | AI có thể hỗ trợ sau này                                        | Lợi ích                       |
| -------------------------- | ------------------------------- | -------------------------------------------------------------------- | ------------------------------- |
| F1 – Tìm dịch vụ       | Khách tự chọn category       | Hiểu câu mô tả tự nhiên và đề xuất category                | Giảm số bước tìm kiếm     |
| F1 – Chọn offering       | Khách tự đọc danh sách     | So sánh offering theo nhu cầu, giá, phạm vi                      | Giúp chọn đúng dịch vụ    |
| F1 – Mô tả vấn đề    | Khách tự viết                | Chuẩn hóa mô tả từ văn bản/ảnh                               | Giảm thông tin thiếu         |
| F1 – Chọn Device         | Khách tự chọn                | Hỏi lại để phân biệt các thiết bị tương tự               | Giảm nhầm thiết bị          |
| F1 – Chọn Provider       | Khách tự lọc                 | Xếp hạng provider phù hợp từ dữ liệu thật                    | Rút ngắn tìm kiếm           |
| F1 – Chọn lịch          | Khách tự chọn slot           | Đề xuất slot tốt theo ưu tiên khách                           | Giảm thao tác                 |
| F3 – Triage Booking       | Staff đọc từng yêu cầu     | Tóm tắt vấn đề, phân loại độ phức tạp                     | Giảm thời gian xử lý        |
| F3 – Quotation            | Staff lập báo giá            | Gợi ý hạng mục và khoảng giá từ dữ liệu lịch sử          | Báo giá nhanh hơn            |
| F3 – Technician Candidate | System lọc theo rule           | Xếp hạng candidate phù hợp                                       | Hỗ trợ điều phối           |
| F3 – Reassignment         | Staff tự tìm người khác    | Đề xuất phương án thay thế                                    | Giảm thời gian tìm người   |
| F4 – Work Update          | Technician tự ghi chú         | Chuyển ghi âm thành Work Update                                   | Giảm nhập liệu               |
| F4 – Evidence             | Staff/Technician tự xem ảnh   | Phân loại ảnh, phát hiện ảnh thiếu/chất lượng kém         | Giảm lỗi bằng chứng         |
| F4 – Parts Request        | Technician tự chọn linh kiện | Gợi ý linh kiện phù hợp                                         | Giảm chọn nhầm vật tư      |
| F4 – Completion Summary   | Technician tự viết            | Tổng hợp Work Update và Evidence thành báo cáo                 | Giảm công việc hành chính  |
| F4 – Customer Support     | Khách tự hỏi trạng thái    | Trả lời dựa trên Booking/Work Update thực tế                   | Giảm yêu cầu hỗ trợ        |
| F5 – Product Search       | Tìm theo keyword/filter        | Tìm theo ngữ nghĩa và nhu cầu                                   | Tìm sản phẩm tự nhiên hơn |
| F5 – Compatibility        | Tra cứu rule/dữ liệu         | Giải thích kết quả tương thích và yêu cầu thêm thông tin | Giảm nhầm linh kiện          |
| F5 – Cart                 | Khách tự thêm sản phẩm     | Gợi ý sản phẩm/phụ kiện liên quan                             | Tăng tiện ích                |
| F5 – Installation         | Khách tự tìm offering        | Đề xuất gói lắp đặt tương thích                            | Giảm sai liên kết            |
| F5 – Return/Warranty      | Khách tự đọc policy         | Hướng dẫn hồ sơ và điều kiện                                | Giảm thời gian hỗ trợ       |

## 6.2. Sơ đồ AI trong kiến trúc tương lai (Component Diagram)

```plantuml
@startuml Future_AI_Architecture
skinparam shadowing false
skinparam componentStyle rectangle

actor "Customer" as Customer
actor "Organization" as Org
actor "Technician" as Tech

package "AI Assistance Layer (External / Future)" as AI {
  component "Intent Understanding" as A1
  component "Context & Entity Resolution" as A2
  component "Recommendation & Ranking" as A3
  component "Workflow Assistant (Drafts)" as A4
  component "Summary & Explanation" as A5

  A1 -right-> A2
  A2 -right-> A3
  A3 -right-> A4
  A4 -right-> A5
}

component "Authorized API Gateway &\nPolicy Enforcement\n(Read / Structured Proposal)" as GW

package "Existing Business Backend (Source of Truth)" as Business {
  component "Catalog & Offering" as B1
  component "Availability & Booking" as B2
  component "Provider & Allocation" as B3
  component "Work Execution" as B4
  component "Commerce & Payment" as B5
  component "Review & Warranty" as B6
}

Customer --> A1
Org --> A1
Tech --> A1

AI <--> GW : Đọc dữ liệu & gửi đề xuất có cấu trúc
GW <--> Business : Kiểm tra quyền, business rule &\nxác nhận người dùng
@enduml
```

AI nằm bên ngoài business domain. Nó đọc dữ liệu và đề xuất hành động qua các API được cấp quyền. Khi cần thực hiện hành động, AI tạo một đề xuất có cấu trúc, Backend kiểm tra lại điều kiện và yêu cầu xác nhận phù hợp.

## 6.3. Ví dụ AI hỗ trợ từng flow

### Flow 1 – Customer

Khách nhập:

> Máy lạnh nhà tôi chạy nhưng không mát, có tiếng kêu và tôi muốn sửa vào chiều thứ bảy.

AI có thể:

1. Nhận diện intent là sửa chữa máy lạnh.
2. Trích xuất triệu chứng.
3. Hỏi khách chọn thiết bị nếu có nhiều máy lạnh.
4. Tìm các offering phù hợp.
5. Đọc địa chỉ đã lưu.
6. Gọi API availability.
7. Đề xuất các slot còn khả dụng.
8. Điền sẵn thông tin booking.
9. Chờ khách xác nhận trước khi tạo booking.

AI không tự tạo booking khi khách chỉ đang hỏi hoặc chưa xác nhận.

### Flow 3 – Organization

AI có thể:

1. Đọc booking mới.
2. Tóm tắt yêu cầu.
3. Phân loại công việc.
4. Đề xuất kỹ thuật viên theo dữ liệu qualification, specialty và schedule.
5. Giải thích tại sao đề xuất người đó.
6. Staff chọn và xác nhận phân công.

AI không tự bỏ qua qualification hoặc schedule chỉ vì candidate có vẻ phù hợp.

### Flow 4 – Technician

AI có thể:

1. Nhận ghi âm của Technician.
2. Chuyển thành Work Update.
3. Tóm tắt ảnh trước/sau.
4. Gợi ý phần bằng chứng còn thiếu.
5. Tạo completion summary.
6. Technician kiểm tra và gửi.

AI không được tự đánh dấu hoàn thành khi Technician chưa xác nhận.

### Flow 5 – Commerce

AI có thể:

1. Hiểu yêu cầu mua hàng tự nhiên.
2. Tìm product theo ngữ nghĩa.
3. Hỏi lại model thiết bị.
4. Kiểm tra compatibility từ API.
5. Gợi ý sản phẩm phù hợp.
6. Gợi ý installation offering.
7. Tạo cart draft.

AI không tự quyết định thanh toán, xác nhận giao dịch hoặc refund.

---

# 7. Những business rule cần chốt để hoàn thiện 4 flow

Sau khi ghép bốn flow, mình thấy có một số điểm phải chốt thành contract nghiệp vụ trước khi tiếp tục sửa UI/API.

## 7.1. Các quyết định quan trọng

| #  | Vấn đề                                   | Quyết định đề xuất                                                                                  |
| -- | ------------------------------------------- | --------------------------------------------------------------------------------------------------------- |
| 1  | Booking có cần Device không?             | Không bắt buộc với mọi category. Chỉ bắt buộc khi offering/policy yêu cầu                       |
| 2  | Availability Preview có giữ slot không?  | Không. Chỉ preview; Backend allocation là nơi xác nhận cuối cùng                                  |
| 3  | Ai được nhận booking?                   | Organization có quyền và đúng offering                                                               |
| 4  | Ai được phân công Technician?          | Organization Staff/Owner có quyền điều phối hoặc cơ chế auto-dispatch được backend kiểm soát |
| 5  | Technician có thể tự nhận việc không? | Chỉ trong phạm vi assignment/offer policy được backend cho phép                                     |
| 6  | Ai được thay đổi giá?                 | Organization theo pricing/quotation policy                                                                |
| 7  | Khách có thể từ chối quotation?        | Có; booking phải đi theo nhánh từ chối/hủy/xử lý lại rõ ràng                                  |
| 8  | Ai xác nhận hoàn thành?                 | Technician gửi completion; Customer nghiệm thu                                                          |
| 9  | Quá hạn nghiệm thu?                      | Backend xử lý theo auto-accept policy và notification delivery evidence                                |
| 10 | Thiếu linh kiện?                          | Booking chuyển `WAITING_FOR_PARTS`, không đánh dấu hoàn thành                                    |
| 11 | Mua sản phẩm có tự tạo booking?        | Chỉ khi khách chọn installation và điều kiện order cho phép                                       |
| 12 | Thanh toán timeout?                        | Xác minh giao dịch; không tự coi là thành công/thất bại                                          |
| 13 | Đánh giá dịch vụ?                      | Chỉ khi booking đủ điều kiện được chấp nhận                                                    |
| 14 | Đánh giá sản phẩm?                     | Chỉ khi order line đủ điều kiện theo trạng thái giao hàng/thanh toán                            |
| 15 | Warranty?                                   | Phân biệt warranty của sản phẩm và warranty của workmanship/service                                |

## 7.2. Các tình huống cần test xuyên suốt

| Scenario                                                     | Kết quả mong muốn                                                                 |
| ------------------------------------------------------------ | ------------------------------------------------------------------------------------ |
| Hai khách cùng chọn một slot                             | Không được cấp phát trùng                                                     |
| Customer tạo booking nhưng request bị gửi lại           | Không tạo hai booking                                                              |
| Provider ngừng hoạt động sau khi khách xem offering     | Backend từ chối khi tạo booking                                                   |
| Technician bị trùng lịch ngay trước lúc assign         | Allocation thất bại, tìm candidate khác                                          |
| Technician không đến được địa điểm                 | Có nhánh báo Organization/reassign                                                |
| Thiếu linh kiện khi đang sửa chữa                       | Booking chờ linh kiện và có thể resume                                          |
| Upload ảnh thành công nhưng lưu metadata thất bại     | Có xử lý object mồ côi                                                          |
| Technician gửi completion hai lần                          | Không tạo hai lần chuyển trạng thái                                            |
| Notification completion bị lỗi                             | Không được khởi động auto-accept như thể khách đã nhận thông báo      |
| Customer yêu cầu sửa lại                                 | Revision loop được kiểm soát                                                    |
| Customer mua sản phẩm hết hàng trong lúc checkout       | Reservation thất bại, yêu cầu cập nhật cart                                    |
| Payment callback đến hai lần                              | Không ghi nhận thanh toán hai lần                                                |
| Merchant giao hàng thất bại                               | Không đánh dấu `DELIVERED`                                                     |
| Khách mua sản phẩm có installation nhưng đơn bị hủy | Booking liên kết phải được xử lý theo policy                                 |
| Khách yêu cầu bảo hành sau thời gian dài              | Kiểm tra snapshot và điều kiện bảo hành, không dựa vào mô tả của khách |

---

# 8. Kiểm tra thực thi End-to-End

## 8.1. Những điểm cần kiểm tra sâu hơn

Đã có cấu trúc không đồng nghĩa với đã xác minh chạy end-to-end.

| Hạng mục        | Việc cần kiểm tra                                                                |
| ----------------- | ----------------------------------------------------------------------------------- |
| Customer Booking  | UI và API có cùng một quy trình tạo booking không                            |
| Provider Queue    | Tất cả trạng thái booking có hiển thị đúng và có đúng action không    |
| Quotation         | Giá, scope, revision và customer approval có nhất quán không                  |
| Technician        | Job Detail, evidence, work update, parts và completion có nối liền không       |
| Allocation        | Có xử lý race condition và stale assignment không                              |
| Commerce Checkout | Cart, inventory reservation, order và payment có đồng bộ không                |
| Installation      | Order và Booking có liên kết đúng và xử lý khi một bên thất bại không |
| Return/Warranty   | Có đủ luồng hậu mãi cho customer và merchant không                          |
| Review            | Có chặn đánh giá sai booking/order line không                                 |
