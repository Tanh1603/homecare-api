# Hướng dẫn triển khai HomeCare trên Azure for Students

Tài liệu triển khai môi trường **DEV / Demo / Bảo vệ KLTN** cho hai repository `homecare-api` và `homecare-ai-agent` trên **một Azure Ubuntu VM duy nhất** dùng Docker Compose, Caddy HTTPS và Neon PostgreSQL.

---

## 1. Sơ đồ kiến trúc triển khai (2 Compose độc lập trên cùng Azure VM)

```mermaid
flowchart TB
    subgraph CLIENT["Client Applications"]
        WEB["Web Portal (Next.js)"]
        MOBILE["Android Customer & Technician"]
    end

    subgraph AZURE["Azure for Students · rg-homecare-dev"]
        subgraph VM["vm-homecare-dev (Ubuntu 24.04 · 4 vCPU · 16 GiB RAM)"]
            subgraph API_STACK["homecare-api-azure (/opt/homecare/api)"]
                CADDY["Caddy · :80 / :443 HTTPS"]
                GW["API Gateway · :8080"]
                DISC["Discovery Service · :8761"]
                BIZ["7 Business Services · :8082-8088 & gRPC :908x"]
                CADDY --> GW
                GW --> BIZ
                BIZ --> DISC
            end

            subgraph AI_STACK["homecare-ai-azure (/opt/homecare/ai-agent)"]
                AIMIG["AI Migrate (one-shot)"]
                AIAPI["AI API · :8000"]
                AIW["AI Worker"]
                AIMIG -.-> AIAPI --> AIW
            end

            GW <-->|"External Docker Network: homecare-network"| AIAPI
        end
    end

    subgraph EXTERNAL["External Managed Services"]
        NEON[("Neon PostgreSQL · 8 Databases")]
        AIVEN[("Aiven Redis · TLS (rediss://)")]
        CLOUDAMQP["CloudAMQP RabbitMQ · AMQPS"]
        SUPA["Supabase Auth & Storage"]
        LLM["External LLM Provider"]
        PAY["VNPAY Sandbox"]
        FCM["Firebase FCM"]
    end

    CLIENT -->|HTTPS| CADDY
    PAY -->|HTTPS IPN| CADDY
    BIZ --> NEON
    AIAPI --> NEON
    AIW --> NEON
    GW --> AIVEN
    BIZ --> AIVEN
    AIAPI --> AIVEN
    AIW --> AIVEN
    BIZ --> CLOUDAMQP
    AIAPI --> CLOUDAMQP
    AIW --> CLOUDAMQP
    BIZ --> SUPA
    AIAPI --> LLM
    AIW --> LLM
    BIZ --> PAY
    BIZ --> FCM
```

## 2. Danh sách Container thuộc `homecare-api` (10 container · 6.400 MB)

`homecare-api` sở hữu hạ tầng Azure, Caddy HTTPS, shared Docker network `homecare-network`, Eureka, API Gateway và 7 Java microservices. Các container AI (`ai-migrate`, `ai-api`, `ai-worker`) được tách hoàn toàn sang repository `homecare-ai-agent` (`/opt/homecare/ai-agent`).

| Container | Image (GHCR / Official) | Internal Port | Public Port | Database | Health Endpoint | RAM Limit |
|---|---|---:|---:|---|---|---:|
| `caddy` | `caddy:2.9-alpine` | `2019` | **`80`, `443`** | — | `/healthz` | 128 MB |
| `api-gateway` | `homecare-gateway-service:<tag>` | `8080` | — | — | `/actuator/health` | 768 MB |
| `discovery-service` | `homecare-discovery-service:<tag>` | `8761` | — | — | `/actuator/health` | 384 MB |
| `household-service` | `homecare-household-service:<tag>` | `8082`, `9082` | — | `household_db` | `/actuator/health` | 768 MB |
| `provider-service` | `homecare-provider-service:<tag>` | `8083`, `9083` | — | `provider_db` | `/actuator/health` | 768 MB |
| `booking-service` | `homecare-booking-service:<tag>` | `8084`, `9084` | — | `booking_db` | `/actuator/health` | 1024 MB |
| `commerce-service` | `homecare-commerce-service:<tag>` | `8085`, `9085` | — | `commerce_db` | `/actuator/health` | 1024 MB |
| `review-service` | `homecare-review-service:<tag>` | `8086` | — | `review_db` | `/actuator/health` | 512 MB |
| `notification-service` | `homecare-notification-service:<tag>` | `8087` | — | `notification_db` | `/actuator/health` | 512 MB |
| `media-service` | `homecare-media-service:<tag>` | `8088`, `9088` | — | `media_db` | `/actuator/health` | 512 MB |

## 3. External Dependencies

- **Neon PostgreSQL:** 1 project, 1 branch DEV, 8 database độc lập (`household_db`, `provider_db`, `booking_db`, `commerce_db`, `review_db`, `notification_db`, `media_db`, `homecare_ai`).
- **Aiven Redis (TLS):** Kết nối trực tiếp qua `REDIS_URL=rediss://...` (JWT blacklist + AI Redis Streams).
- **CloudAMQP RabbitMQ (AMQPS):** Kết nối trực tiếp qua `RABBITMQ_URL=amqps://...` (domain events + AI worker queue).
- **Supabase:** Auth (JWT/JWKS) & Storage (`public-catalog`, `media-staging`, `booking-work-evidence`, `organization-evidence`).
- **External LLM Provider:** OpenAI-compatible API (không chạy Ollama/LLM local trên VM).
- **VNPAY Sandbox:** Thanh toán trực tuyến + IPN HTTPS.
- **Firebase FCM:** Push notification (tùy chọn).

## 4. Yêu cầu Azure for Students

- Tài khoản Azure for Students đang active (100 USD credit / 12 tháng đầu).
- Cài sẵn trên máy quản trị Windows: **Azure CLI (`az`)**, **Bicep CLI (`az bicep install`)**, **GitHub CLI (`gh`)**.

## 5. Kiểm tra Subscription và Region được phép

```powershell
az login
az account show --output table
az account list-locations --query "[?name=='taiwannorth' || name=='southeastasia' || name=='eastasia' || name=='japaneast'].{Name:name, Display:displayName}" -o table
```

Region mặc định là **`taiwannorth`** (đọc từ biến duy nhất `AZURE_LOCATION` trong `main.bicepparam` và `azure-infrastructure.yml`, fallback thủ công: **`eastasia`** — không tự động chuyển region). Resource Group sẵn có `rg-homecare-dev` (dù metadata đang ở `southeastasia`) được **tái sử dụng nguyên vẹn**, không xóa hay tạo lại; tài nguyên VM/Key Vault vẫn triển khai tại `AZURE_LOCATION`.

## 6. Kiểm tra vCPU Quota và VM SKU

```powershell
az vm list-usage --location taiwannorth -o table | Select-String -Pattern "BS|Basv2|Total Regional vCPUs"
az vm list-skus --location taiwannorth --size Standard_B4as_v2 --all -o table
```

## 7. Hướng dẫn Azure CLI trên Windows PowerShell

```powershell
winget install -e --id Microsoft.AzureCLI
winget install -e --id GitHub.cli
az bicep install
az bicep version
```

## 8. Tự động thiết lập Azure OIDC & GitHub Environment (`bootstrap.ps1`) và Kiểm tra trước triển khai (`preflight.ps1`)

Script `deploy/azure/bootstrap.ps1` chạy **idempotent** (tái sử dụng Resource Group `rg-homecare-dev` và GitHub Environment `azure-dev` sẵn có, **giữ nguyên** protection rules/secrets, phát hiện App Registration thủ công mà không sửa/xóa, báo drift biến môi trường và chỉ ghi đè khi truyền `-Force`). **Không tạo VM hay tài nguyên tính phí.**

Phân tách quyền tối thiểu theo vai trò (`-RoleScope`):
- **`infra`** (`id-homecare-infra-dev`): `Contributor` phạm vi `rg-homecare-dev` — gán vào biến `AZURE_INFRA_CLIENT_ID` của `homecare-api` (dùng cho `azure-infrastructure.yml`).
- **`api-deploy`** (`id-homecare-api-deploy-dev`): `Virtual Machine Contributor` chỉ trên `vm-homecare-dev` — gán vào `AZURE_CLIENT_ID` của `homecare-api` (dùng cho `deploy-azure.yml`).
- **`ai-deploy`** (`id-homecare-ai-deploy-dev`): `Virtual Machine Contributor` chỉ trên `vm-homecare-dev` — gán vào `AZURE_CLIENT_ID` của `homecare-ai-agent` (dùng cho `deploy-azure.yml`).

```powershell
# 1. Xem trước toàn bộ thao tác (không thực hiện thay đổi nào)
powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 -RoleScope infra -WhatIf

# 2. Bootstrap quyền hạ tầng Bicep cho homecare-api (AZURE_INFRA_CLIENT_ID)
powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 `
  -RoleScope infra `
  -ResourceGroup rg-homecare-dev `
  -Location taiwannorth `
  -VmName vm-homecare-dev `
  -IdentityName id-homecare-infra-dev `
  -GitHubRepo homecare-api `
  -AllowedBranch main

# 3. Bootstrap quyền deploy ứng dụng cho homecare-api (AZURE_CLIENT_ID, chỉ trên VM)
powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 `
  -RoleScope api-deploy `
  -ResourceGroup rg-homecare-dev `
  -Location taiwannorth `
  -VmName vm-homecare-dev `
  -IdentityName id-homecare-api-deploy-dev `
  -GitHubRepo homecare-api `
  -AllowedBranch main

# 4. Bootstrap quyền deploy ứng dụng cho homecare-ai-agent (AZURE_CLIENT_ID, chỉ trên VM)
powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 `
  -RoleScope ai-deploy `
  -ResourceGroup rg-homecare-dev `
  -Location taiwannorth `
  -VmName vm-homecare-dev `
  -IdentityName id-homecare-ai-deploy-dev `
  -GitHubRepo homecare-ai-agent `
  -AllowedBranch main
```

- **Chú ý:**
  - Nếu GitHub repo bật OIDC subject mới (immutable `repo_id`/`environment`), thêm cờ `-UseImmutableOidc`.
  - Nếu trước đó đã có App Registration tạo tay hoặc biến GitHub Environment đã gán giá trị khác, `bootstrap.ps1` sẽ **bỏ qua (Skipped)** và cảnh báo drift — chỉ ghi đè khi bạn chủ động truyền `-Force`.
  - Trước khi chạy `Azure Infrastructure` (Bicep) hoặc lần đầu deploy, chạy kiểm tra chỉ-đọc:
    ```powershell
    powershell -ExecutionPolicy Bypass -File .\deploy\azure\preflight.ps1
    ```
    (`preflight.ps1` kiểm tra subscription, region, vCPU quota, RG, App Registration thủ công, 3 Managed Identities, OIDC, RBAC, GitHub Environment, các biến và sự tồn tại của secret `AZURE_VM_SSH_PUBLIC_KEY` — **không bao giờ in giá trị secret**).
  - Nếu VM chưa tồn tại khi chạy bước 3 & 4, bước gán `Virtual Machine Contributor` sẽ tự bỏ qua an toàn; sau khi Bicep tạo xong VM, chạy lại bước 3 & 4 một lần nữa để gán quyền trên VM.

Sau khi bootstrap xong, tạo 1 SSH key trên máy quản trị và nạp **public key** vào GitHub Environment Secret `AZURE_VM_SSH_PUBLIC_KEY` (Environment `azure-dev`):

```powershell
ssh-keygen -t ed25519 -C "homecare-azure-dev" -f "$env:USERPROFILE\.ssh\homecare_azure_ed25519"
Get-Content "$env:USERPROFILE\.ssh\homecare_azure_ed25519.pub" | gh secret set AZURE_VM_SSH_PUBLIC_KEY --env azure-dev --repo Tanh1603/homecare-api
```

## 9. Cấu hình GHCR (Private Images)

- Workflow `publish-images.yml` (`homecare-api`) và `publish-image.yml` (`homecare-ai-agent`) build & push image theo tag bất biến `sha-<12-ký-tự>` sau khi CI pass trên `main`, rồi gọi trực tiếp reusable workflow `deploy-azure.yml` (`workflow_call`) với đúng `image_tag` và `ref_sha` vừa publish.
- Để VM pull image private từ `ghcr.io`: trên GitHub → **Settings → Developer settings → Personal access tokens → Tokens (classic)**, tạo 1 **Classic PAT** chỉ có scope **`read:packages`** (GitHub personal-account GHCR packages hiện yêu cầu Classic PAT cho `read:packages`, không dùng Fine-grained PAT), sau đó đặt `GHCR_USERNAME` và `GHCR_READ_TOKEN` trong `/opt/homecare/api/.env` và `/opt/homecare/ai-agent/.env`.

## 10. Tự động đồng bộ Environment Variables an toàn (`sync-env.ps1` → Key Vault → VM)

Mỗi repository quản lý file cấu hình độc lập (`deploy/azure/.env` bị bỏ qua bởi `.gitignore`, **không bao giờ commit secret**):
- **API:** copy `homecare-api/deploy/azure/.env.example` → `homecare-api/deploy/azure/.env`
- **AI Agent:** copy `homecare-ai-agent/deploy/azure/.env.example` → `homecare-ai-agent/deploy/azure/.env`

Sau khi điền đầy đủ giá trị thật, chạy `sync-env.ps1` trên từng repo để kiểm tra khóa bắt buộc/placeholder và nạp vào GitHub Environment Secret **`AZURE_ENV_FILE`** (qua stdin của `gh secret set`, không in secret hay truyền qua tham số CLI):

```powershell
# Trong homecare-api/
powershell -ExecutionPolicy Bypass -File .\deploy\azure\sync-env.ps1 -WhatIf
powershell -ExecutionPolicy Bypass -File .\deploy\azure\sync-env.ps1

# Trong homecare-ai-agent/
powershell -ExecutionPolicy Bypass -File .\deploy\azure\sync-env.ps1 -WhatIf
powershell -ExecutionPolicy Bypass -File .\deploy\azure\sync-env.ps1
```

**Cơ chế giao nhận secret lên Azure VM (không truyền secret qua Azure Run Command parameters, CLI args, logs hay artifacts):**
1. Bicep (`main.bicep`) bật **System-Assigned Managed Identity** cho VM và tạo **Azure Key Vault** (`enableRbacAuthorization: true`).
2. Sau khi Bicep apply xong, chạy lại `bootstrap.ps1` (với tài khoản quản trị Azure CLI của bạn) để cấp `Key Vault Secrets User` cho VM Managed Identity và `Key Vault Secrets Officer` trên Key Vault cho `id-homecare-api-deploy-dev` / `id-homecare-ai-deploy-dev`, đồng thời lưu tên vault vào biến `AZURE_KEY_VAULT_NAME` (giữ `id-homecare-infra-dev` ở mức tối thiểu `Contributor`, không cần `Owner`).
3. Khi deploy, GitHub Actions kiểm tra `AZURE_ENV_FILE` (không rỗng, đủ khóa bắt buộc) rồi ghi vào Key Vault (`homecare-api-env` cho API, `homecare-ai-env` cho AI) bằng `--file`.
4. Trên VM, `deploy.sh` dùng VM Managed Identity (IMDS) tải secret trực tiếp từ Key Vault qua HTTPS, kiểm tra hợp lệ trước khi ghi nguyên tử (`mktemp` + `chmod 600` + `mv -f`) vào `/opt/homecare/api/.env` và `/opt/homecare/ai-agent/.env` — **không bao giờ ghi đè cấu hình hợp lệ bằng nội dung rỗng/lỗi**, và không `source` `.env` bằng Bash (hỗ trợ an toàn chuỗi Neon chứa `&`).

## 11. Cấu hình Neon PostgreSQL (8 Database)

- Giữ nguyên Neon project và dữ liệu DEV hiện tại.
- Dùng **direct connection string** (không dùng `-pooler`) kèm `?sslmode=require`.
- Nếu tên DB trên Neon khác với 8 tên mặc định, chỉ cần sửa `*_DB_URL` và `AI_DATABASE_URL` trong `.env.azure`.
- **An toàn schema:** Giữ `FLYWAY_ENABLED=true`, `JPA_DDL_AUTO=validate`. Với AI Agent, `deploy.sh` chạy container `ai-migrate` (`alembic upgrade head`) một lần trước khi bật `ai-api` và `ai-worker` (tránh 2 container migrate đồng thời).
- **Giảm compute Neon cho DEV:** HikariCP giới hạn `max=2..5`, `min-idle=0`; SQLAlchemy giới hạn `AI_DB_POOL_SIZE=3`, `AI_DB_MAX_OVERFLOW=2`; các polling job nền đã được giãn nhịp hợp lý trong `.env.azure.example`.

## 12. Cấu hình Aiven Redis (TLS) và CloudAMQP RabbitMQ (AMQPS)

- **Không triển khai Redis hoặc RabbitMQ trên Azure VM** — toàn bộ ứng dụng kết nối trực tiếp tới dịch vụ managed hiện có qua TLS/AMQPS.
- **Aiven Redis (TLS):** Cấu hình `REDIS_URL=rediss://default:<password>@<host>:<port>/0` trong `.env.azure`. Kiểm tra policy trên Aiven Console đặt `noeviction` (hoặc tương đương) để không bị đẩy JWT blacklist và Redis Streams của AI.
- **CloudAMQP (AMQPS):** Cấu hình `RABBITMQ_URL=amqps://<user>:<password>@<host>/<vhost>` trong `.env.azure`. Spring Boot (`spring.rabbitmq.addresses`) và `homecare-ai-agent` (`AI_RABBITMQ_URL`) tự động bật TLS khi scheme là `amqps://`.
- **Local dev:** Giữ nguyên `compose.infra.yml` trên máy cá nhân, không bị ảnh hưởng.

## 13. Cấu hình DNS và HTTPS (Caddy)

- Bicep tự tạo Static Public IPv4 gắn nhãn DNS `<dnsLabel>.<location>.cloudapp.azure.com` (miễn phí).
- Đặt `HOMECARE_DOMAIN=<dnsLabel>.<location>.cloudapp.azure.com` trong `.env.azure`.
- Caddy tự động cấp chứng chỉ HTTPS Let's Encrypt qua port `80`/`443`, chặn `/actuator/*` & `/swagger-ui*` từ internet (`403`), và hỗ trợ AI SSE streaming (`flush_interval -1`, timeout `300s`).

## 14. Cấu hình VNPAY Public IPN và Return URL

- **VNPAY IPN URL** (cấu hình trên cổng `sandbox.vnpayment.vn`):
  `https://<HOMECARE_DOMAIN>/api/v1/payments/vnpay/ipn`
- **VNPAY Return URL (Web):** đặt `VNPAY_RETURN_URL` trỏ về URL Web Portal (`/orders/payment-result`). Mobile Android tự truyền `homecare://payment-result`.

## 15. Cấu hình Web Portal & Android Client

- **Web Portal (`homecare-web`):** `NEXT_PUBLIC_API_BASE_URL=https://<HOMECARE_DOMAIN>/api/v1` và thêm origin Web vào `CORS_ALLOWED_ORIGINS` trên VM.
- **Android (`homecare-mobile/.env`):** `API_BASE_URL=https://<HOMECARE_DOMAIN>/api/v1/`.

## 16. Chạy Infrastructure What-If, Provision VM & Post-Provision Bootstrap (Bắt buộc)

Chạy GitHub Actions workflow **`Azure Infrastructure`** (`workflow_dispatch`):
1. Chọn `mode: what-if` và nhập `dns_label` (ví dụ `homecare-api-dev-uit` → FQDN `homecare-api-dev-uit.taiwannorth.cloudapp.azure.com`) để xem trước thay đổi.
2. Sau khi duyệt `what-if`, chạy lại với `mode: apply` để tạo VM (`Standard_B4as_v2` tại `AZURE_LOCATION`) và Azure Key Vault. Ghi nhận output `fqdn`, `httpsBaseUrl`, `keyVaultName`.
3. **Bắt buộc chạy lại `bootstrap.ps1` sau khi provision xong** (vì trước bước `apply`, VM và Key Vault chưa tồn tại, đồng thời `id-homecare-infra-dev` chỉ giữ quyền `Contributor`, không cấp `Owner`):
   ```powershell
   powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 -RoleScope api-deploy -Location taiwannorth
   powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 -RoleScope ai-deploy -Location taiwannorth
   powershell -ExecutionPolicy Bypass -File .\deploy\azure\preflight.ps1 -Location taiwannorth
   ```
   Bước này tự động gán: `Virtual Machine Contributor` trên VM và `Key Vault Secrets Officer` trên Key Vault cho 2 deploy identity, `Key Vault Secrets User` cho VM Managed Identity, và đồng bộ biến `AZURE_KEY_VAULT_NAME`.

## 17. Deployment lần đầu & Tự động sau khi merge `main`

1. Nạp cấu hình ứng dụng từ máy cá nhân lên GitHub Environment Secret `AZURE_ENV_FILE` bằng `sync-env.ps1` trên từng repo (không cần SSH tạo `.env` thủ công trên VM — Key Vault sync tự động ghi nguyên tử `chmod 600` khi deploy):
   ```powershell
   # Trong homecare-api/ và homecare-ai-agent/
   powershell -ExecutionPolicy Bypass -File .\deploy\azure\sync-env.ps1
   ```
2. Merge vào `main` (hoặc chạy tay `workflow_dispatch`):
   - `homecare-api`: `API CI` → `Publish Backend Images (GHCR)` → `Deploy API to Azure DEV` (tự động).
   - `homecare-ai-agent`: `CI` → `Publish AI Image (GHCR)` → `Deploy AI Agent to Azure DEV` (tự động).
3. **Bảo vệ credit:** Cả 2 workflow deploy đều kiểm tra `PowerState` trước — nếu VM đang `deallocated`, workflow bỏ qua an toàn và **không tự bật VM**. Khi 2 repo deploy trùng lúc, Run Command tự retry có giới hạn kèm backoff (`20s → 40s → 80s`).

## 18. Deployment các lần tiếp theo

Mỗi repo deploy độc lập khi merge vào `main` hoặc chạy tay `workflow_dispatch` (không cần `repository_dispatch` chéo).

## 19. Health Check

```bash
bash /opt/homecare/api/healthcheck.sh
bash /opt/homecare/ai-agent/healthcheck.sh
```

Kiểm tra độc lập 10 container API (+ HTTPS Caddy `/healthz` `200` & chặn `/actuator/health` `403`) và 2 container AI (`/ready` + worker process).

## 20. Rollback

Chạy `workflow_dispatch` trên repo tương ứng với `action=rollback` và `confirm_schema_compat=true`. Không tự downgrade database và không chạy `docker compose down -v`.

## 21. Xem Logs & Troubleshooting

```bash
docker compose --env-file /opt/homecare/api/.env -f /opt/homecare/api/compose.azure.yml ps
docker compose --env-file /opt/homecare/ai-agent/.env -f /opt/homecare/ai-agent/compose.azure.yml ps
docker logs --tail 100 api-gateway
docker logs --tail 100 homecare-ai-api
docker logs --tail 100 caddy
```

## 22. Quản lý bật / tắt / deallocate VM ngay trong VS Code (Tiết kiệm Credit)

```powershell
# Bật VM khi cần test tích hợp, VNPAY IPN, demo hoặc bảo vệ KLTN
az vm start --resource-group rg-homecare-dev --name vm-homecare-dev

# Kiểm tra trạng thái hiện tại của VM
az vm show --resource-group rg-homecare-dev --name vm-homecare-dev --show-details --query powerState --output tsv

# Tắt hẳn (deallocate) để ngừng tính phí Compute VM
az vm deallocate --resource-group rg-homecare-dev --name vm-homecare-dev

# Kiểm tra tất cả VM trong subscription
az vm list --show-details --query "[].{Name:name,Status:powerState,Size:hardwareProfile.vmSize}" --output table
```

> **Lưu ý quan trọng:** Đừng chỉ chạy `sudo shutdown now` trong Ubuntu — VM ở trạng thái `Stopped (Allocated)` vẫn bị tính phí Compute. Luôn dùng `az vm deallocate`. Khi VM đã deallocate, Managed OS Disk 64 GiB và Standard Public IP vẫn có thể phát sinh chi phí nhỏ.

## 23. Backup, Restore & Persistence

- **PostgreSQL:** Sao lưu & Point-in-Time Recovery quản lý trực tiếp trên Neon Console.
- **VM Volumes (`caddy_data`, `caddy_config`):** Lưu chứng chỉ Let's Encrypt; không chạy `docker compose down -v`. Release manifest lưu độc lập tại `/opt/homecare/api/releases/{current,previous}.env` và `/opt/homecare/ai-agent/releases/{current,previous}.env`.

## 24. Auto-shutdown bằng IaC, Budget Alert & Checklist chi phí

- **Auto-shutdown quản lý bằng Git (`main.bicepparam`):** Mặc định tự tắt VM lúc **22:00 (`SE Asia Standard Time`, UTC+7)** và đọc email thông báo từ GitHub Environment Variable `AZURE_NOTIFICATION_EMAIL` (truyền tự động trong `azure-infrastructure.yml` hoặc đặt qua `bootstrap.ps1 -RoleScope infra -NotificationEmail <gmail>`). Nếu bỏ trống, VM vẫn tắt lúc 22:00 nhưng tắt thông báo email.
- **Theo dõi chi phí:** Azure Portal → **Subscriptions → Azure for Students → Cost Management → Cost analysis** (Scope: `Azure for Students`, Date range: `This month`, Granularity: `Daily`, Group by: `Service name` hoặc `Resource`).
- **Budget Alert:** Tạo Budget \$10/tháng với các ngưỡng cảnh báo email (nếu subscription mới chưa thấy mục **Budgets**, chờ tối đa 48 giờ hoặc kiểm tra đúng Directory/Scope).

**Checklist trước khi tạo VM:**
- Kiểm tra số dư credit Azure for Students, giữ Spending Limit, không nâng cấp Pay-As-You-Go.
- Tạo Budget \$10/tháng + cấu hình ngưỡng cảnh báo email.
- Đặt `AZURE_NOTIFICATION_EMAIL` trong GitHub Environment `azure-dev` của `homecare-api`.
- Kiểm tra giá VM và quota tại `taiwannorth`, chạy `preflight.ps1` và `Azure Infrastructure` (`what-if`).

**Checklist sau khi tạo VM:**
- Xác nhận Auto-shutdown lúc 22:00 và email thông báo trước khi tắt.
- Xác nhận GitHub Actions bỏ qua an toàn khi VM đang `deallocated`.
- Kiểm tra Cost Analysis sau 24 giờ và `az vm deallocate` sau mỗi phiên test/demo.

## 25. Dọn dẹp tài nguyên sau khi bảo vệ KLTN

```powershell
# Xóa toàn bộ tài nguyên Azure trong Resource Group (VM, Disk, IP, VNet, NSG, Managed Identity)
az group delete --name rg-homecare-dev --yes --no-wait
```
