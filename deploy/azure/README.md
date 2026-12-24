# Hướng dẫn triển khai HomeCare Backend (`homecare-api`) trên Azure

Tài liệu kỹ thuật triển khai môi trường **DEV / Demo / Bảo vệ KLTN** cho `homecare-api` trên **Azure for Students** bằng Bicep, Docker Compose, Caddy HTTPS, Azure Key Vault và GitHub Actions OIDC.

---

## Mục lục nhanh

- [Tiếp tục triển khai khi hạ tầng Azure đã tồn tại](#tiếp-tục-triển-khai-khi-hạ-tầng-azure-đã-tồn-tại)
- [Quick Start & Kiến trúc tổng thể](#quick-start--kiến-trúc-tổng-thể)
- [Phase 0 — Kiến trúc, phân tách trách nhiệm & công cụ](#phase-0--kiến-trúc-phân-tách-trách-nhiệm--công-cụ)
- [Phase 1 — Tài khoản Azure, Subscription, Policy & Quota](#phase-1--tài-khoản-azure-subscription-policy--quota)
- [Phase 2 — Bootstrap GitHub Environment & Azure OIDC](#phase-2--bootstrap-github-environment--azure-oidc)
- [Phase 3 — Cấu hình môi trường ứng dụng (`.env` & `sync-env.ps1`)](#phase-3--cấu-hình-môi-trường-ứng-dụng-env--sync-envps1)
- [Phase 4 — Khởi tạo hạ tầng Azure (Bicep)](#phase-4--khởi-tạo-hạ-tầng-azure-bicep)
- [Phase 5 — Kiểm tra Cloud-init, Docker & khắc phục `pipefail`](#phase-5--kiểm-tra-cloud-init-docker--khắc-phục-pipefail)
- [Phase 6 — Post-provision Bootstrap bắt buộc (VM & Key Vault RBAC)](#phase-6--post-provision-bootstrap-bắt-buộc-vm--key-vault-rbac)
- [Phase 7 — Triển khai ứng dụng lần đầu (First Application Deployment)](#phase-7--triển-khai-ứng-dụng-lần-đầu-first-application-deployment)
- [Phase 8 — Triển khai AI Agent (`homecare-ai-agent`)](#phase-8--triển-khai-ai-agent-homecare-ai-agent)
- [Phase 9 — Kiểm thử tích hợp & Smoke Test sau triển khai](#phase-9--kiểm-thử-tích-hợp--smoke-test-sau-triển-khai)
- [Phase 10 — Quy trình triển khai các lần tiếp theo](#phase-10--quy-trình-triển-khai-các-lần-tiếp-theo)
- [Phase 11 — Giám sát, Rollback & Khôi phục sự cố](#phase-11--giám-sát-rollback--khôi-phục-sự-cố)
- [Phase 12 — Quản trị chi phí & Vận hành Demo](#phase-12--quản-trị-chi-phí--vận-hành-demo)

---

## Tiếp tục triển khai khi hạ tầng Azure đã tồn tại

> **Áp dụng cho trạng thái hiện tại của HomeCare:** Hạ tầng Azure (`rg-homecare-dev`, `vm-homecare-dev` tại `eastasia`, `Standard_B4as_v2`, Key Vault, Docker Engine/Compose, `homecare-network`), 3 Managed Identities, OIDC, RBAC và `AZURE_ENV_FILE` đã sẵn sàng. **Không chạy lại Bicep provision khi hạ tầng đang hoạt động ổn định.**

Thứ tự ngắn nhất và chính xác để triển khai ứng dụng lần đầu:

1. **Chạy lại preflight đã sửa logic quota cho VM sẵn có:**
   ```powershell
   powershell -ExecutionPolicy Bypass -File .\deploy\azure\preflight.ps1 -Location eastasia
   ```
2. **Xác nhận VM đang chạy & Docker sẵn sàng:**
   ```powershell
   az vm show --resource-group rg-homecare-dev --name vm-homecare-dev --show-details --query powerState -o tsv
   az vm run-command invoke --resource-group rg-homecare-dev --name vm-homecare-dev --command-id RunShellScript --scripts "docker --version && docker compose version && docker network inspect homecare-network --format '{{.Name}}'"
   ```
3. **Xác nhận cấu hình `.env` cục bộ hợp lệ (nếu vừa sửa `.env` thì chạy lại `sync-env.ps1`):**
   ```powershell
   powershell -ExecutionPolicy Bypass -File .\deploy\azure\sync-env.ps1 -WhatIf
   ```
4. **Kiểm tra trạng thái CI trên PR của `homecare-api` (PR #46):**
   ```powershell
   gh pr checks 46 --repo Tanh1603/homecare-api
   ```
5. **Merge `homecare-api` PR #46 vào `main` sau khi review.**
6. **Theo dõi tự động `API CI` → `Publish Backend Images (GHCR)` → `Deploy API to Azure DEV`:**
   ```powershell
   gh run list --repo Tanh1603/homecare-api --limit 5
   gh run watch --repo Tanh1603/homecare-api
   ```
7. **Xác nhận 10 container API và HTTPS công khai:**
   ```powershell
   curl.exe -fsS https://homecare-api-uit.eastasia.cloudapp.azure.com/healthz
   curl.exe -s -o NUL -w "%{http_code}\n" https://homecare-api-uit.eastasia.cloudapp.azure.com/actuator/health
   ```
8. **Kiểm tra trạng thái CI trên PR của `homecare-ai-agent` (PR #11):**
   ```powershell
   gh pr checks 11 --repo Tanh1603/homecare-ai-agent
   ```
9. **Merge `homecare-ai-agent` PR #11 vào `main` sau khi review.**
10. **Theo dõi tự động `CI` → `Publish AI Image (GHCR)` → `Deploy AI Agent to Azure DEV` (chạy Alembic `ai-migrate` rồi bật `ai-api`, `ai-worker`):**
    ```powershell
    gh run list --repo Tanh1603/homecare-ai-agent --limit 5
    gh run watch --repo Tanh1603/homecare-ai-agent
    ```
11. **Xác nhận đủ 12 container runtime (10 API + 2 AI) đang `healthy`/`running`.**
12. **Xác nhận giao tiếp 2 chiều Gateway ↔ AI Agent** (xem [Phase 8](#phase-8--triển-khai-ai-agent-homecare-ai-agent)).
13. **Cập nhật URL API cho Web Portal (`NEXT_PUBLIC_API_BASE_URL`) và Android (`API_BASE_URL`).**
14. **Chạy smoke test các luồng lõi trước khi chạy bộ QA01–QA56** (xem [Phase 9](#phase-9--kiểm-thử-tích-hợp--smoke-test-sau-triển-khai)).
15. **Deallocate VM ngay sau phiên kiểm thử để tiết kiệm credit:**
    ```powershell
    az vm deallocate --resource-group rg-homecare-dev --name vm-homecare-dev
    ```

---

## Quick Start & Kiến trúc tổng thể

```mermaid
flowchart TB
    subgraph CLIENT["Client Applications"]
        WEB["Web Portal (Next.js)"]
        MOBILE["Android Customer & Technician"]
    end

    subgraph AZURE["Azure for Students · rg-homecare-dev (RG metadata: southeastasia)"]
        KV["Azure Key Vault (eastasia)\nSecrets: homecare-api-env, homecare-ai-env"]
        subgraph VM["vm-homecare-dev · eastasia · Standard_B4as_v2 (4 vCPU, 16 GiB RAM)"]
            subgraph API_STACK["homecare-api-azure (/opt/homecare/api · 10 containers)"]
                CADDY["Caddy :80/:443 HTTPS"]
                GW["API Gateway :8080"]
                DISC["Discovery (Eureka) :8761"]
                BIZ["7 Java Microservices :8082-8088, gRPC :908x"]
                CADDY --> GW --> BIZ
                GW --- DISC
                BIZ --- DISC
            end
            subgraph AI_STACK["homecare-ai-azure (/opt/homecare/ai-agent · 2 runtime + 1 one-shot)"]
                AIMIG["ai-migrate (Alembic one-shot)"]
                AIAPI["ai-api :8000"]
                AIW["ai-worker"]
                AIMIG -.-> AIAPI --> AIW
            end
            GW <-->|"External Docker Network: homecare-network"| AIAPI
        end
        VM -.->|"VM System-Assigned MI\n(Key Vault Secrets User)"| KV
    end

    subgraph EXTERNAL["External Managed Services"]
        NEON[("Neon PostgreSQL · 8 DBs")]
        AIVEN[("Aiven Redis/Valkey · TLS")]
        CLOUDAMQP["CloudAMQP · AMQPS"]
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

### Checklist các giai đoạn (Tự động vs Thủ công)

| Phase | Nội dung | Hình thức | Tần suất |
|---|---|---|---|
| **Phase 1** | Kích hoạt Azure for Students, Budget Alert, kiểm tra Policy & Quota | Thủ công | 1 lần |
| **Phase 2** | Bootstrap OIDC Managed Identities & GitHub Environment (`bootstrap.ps1`) | Script tự động (chạy tay) | 1 lần (+ lặp lại sau Phase 4) |
| **Phase 3** | Điền `deploy/azure/.env` và đẩy lên `AZURE_ENV_FILE` (`sync-env.ps1`) | Script tự động (chạy tay) | Khi đổi cấu hình/secret |
| **Phase 4** | Tạo VM, VNet, NSG, Public IP, Key Vault, Auto-shutdown (`Azure Infrastructure`) | GitHub Actions (`workflow_dispatch`) | 1 lần (hoặc khi đổi Bicep) |
| **Phase 5** | Xác minh `cloud-init`, Docker Engine/Compose, `homecare-network` | Tự động khi boot VM (kiểm tra tay) | 1 lần |
| **Phase 6** | Post-provision bootstrap cấp RBAC cho VM & Key Vault | Script tự động (chạy tay) | 1 lần sau Phase 4 |
| **Phase 7–8** | Publish GHCR → Sync Key Vault → Deploy API (10 container) & AI (2 container) | Tự động khi merge `main` | Mỗi bản phát hành |
| **Phase 9–12** | Smoke test, giám sát, rollback (thủ công), start/deallocate VM | Thủ công / Theo nhu cầu | Hàng ngày / Trước & sau demo |

---

## Phase 0 — Kiến trúc, phân tách trách nhiệm & công cụ

### Phân tách trách nhiệm hai repository

| Thành phần | `homecare-api` | `homecare-ai-agent` |
|---|---|---|
| Azure Bicep, VM, VNet, NSG, Public IP, Key Vault, `cloud-init.yml` | Sở hữu | Dùng chung |
| Caddy HTTPS (`:80`, `:443`), shared Docker network `homecare-network` | Sở hữu | Dùng chung |
| Eureka Discovery, API Gateway, 7 Java Microservices (10 container) | Sở hữu (`/opt/homecare/api`) | — |
| `ai-migrate` (one-shot Alembic), `ai-api` (`:8000`), `ai-worker` (2 runtime container) | — | Sở hữu (`/opt/homecare/ai-agent`) |
| GitHub Environment Secret `AZURE_ENV_FILE` & Key Vault secret | `homecare-api-env` | `homecare-ai-env` |
| CI/CD Publish & Deploy độc lập | `API CI` → `Publish Backend Images (GHCR)` → `Deploy API to Azure DEV` | `CI` → `Publish AI Image (GHCR)` → `Deploy AI Agent to Azure DEV` |

> **Lưu ý hạ tầng:** Không triển khai container PostgreSQL, Redis hay RabbitMQ cục bộ trên Azure VM; toàn bộ sử dụng dịch vụ managed bên ngoài (Neon, Aiven TLS, CloudAMQP AMQPS, Supabase, VNPAY, FCM, External LLM).

### Danh sách 10 container runtime của `homecare-api`

| Container | Image | Port nội bộ | Port public | Database (Neon) | Healthcheck | Giới hạn RAM |
|---|---|---:|---:|---|---|---:|
| `caddy` | `caddy:2.9-alpine` | `2019` | **`80`, `443`** | — | `wget http://127.0.0.1:2019/config/` | 128 MB |
| `api-gateway` | `ghcr.io/<owner>/homecare-gateway-service:<tag>` | `8080` | — | — | `http://127.0.0.1:8080/actuator/health` | 768 MB |
| `discovery-service` | `ghcr.io/<owner>/homecare-discovery-service:<tag>` | `8761` | — | — | `http://127.0.0.1:8761/actuator/health` | 512 MB |
| `household-service` | `ghcr.io/<owner>/homecare-household-service:<tag>` | `8082`, `9082` | — | `household_db` | `http://127.0.0.1:8082/actuator/health` | 768 MB |
| `provider-service` | `ghcr.io/<owner>/homecare-provider-service:<tag>` | `8083`, `9083` | — | `provider_db` | `http://127.0.0.1:8083/actuator/health` | 768 MB |
| `booking-service` | `ghcr.io/<owner>/homecare-booking-service:<tag>` | `8084`, `9084` | — | `booking_db` | `http://127.0.0.1:8084/actuator/health` | 1024 MB |
| `commerce-service` | `ghcr.io/<owner>/homecare-commerce-service:<tag>` | `8085`, `9085` | — | `commerce_db` | `http://127.0.0.1:8085/actuator/health` | 1024 MB |
| `review-service` | `ghcr.io/<owner>/homecare-review-service:<tag>` | `8086` | — | `review_db` | `http://127.0.0.1:8086/actuator/health` | 512 MB |
| `notification-service` | `ghcr.io/<owner>/homecare-notification-service:<tag>` | `8087` | — | `notification_db` | `http://127.0.0.1:8087/actuator/health` | 512 MB |
| `media-service` | `ghcr.io/<owner>/homecare-media-service:<tag>` | `8088`, `9088` | — | `media_db` | `http://127.0.0.1:8088/actuator/health` | 512 MB |

- **Định tuyến nội bộ:** Gateway gọi 7 Java microservices qua Eureka + Spring Cloud LoadBalancer (`lb://household-service`, ..., `lb://media-service`) và gọi AI Agent qua Docker DNS (`http://ai-api:8000`). Các dịch vụ Java gọi gRPC nội bộ qua `static://<service>:908x`.

### Cài đặt & kiểm tra công cụ trên Windows PowerShell

```powershell
winget install -e --id Microsoft.AzureCLI
winget install -e --id GitHub.cli
winget install -e --id Git.Git
az bicep install

# Kiểm tra phiên bản
$PSVersionTable.PSVersion
git --version
az version
az bicep version
gh --version
docker --version
docker compose version
```

---

## Phase 1 — Tài khoản Azure, Subscription, Policy & Quota

1. **Đăng nhập và chọn subscription Azure for Students:**
   ```powershell
   az login
   az account list --output table
   az account set --subscription "Azure for Students"
   az account show --query "{Name:name, SubscriptionId:id, TenantId:tenantId, State:state}" -o table
   gh auth login
   gh auth status
   ```
2. **Bảo vệ credit & Budget Alert:**
   - Giữ **Spending Limit** ở trạng thái bật; không nâng cấp lên Pay-As-You-Go.
   - Azure Portal → **Cost Management + Billing → Budgets** → tạo Budget \$10/tháng với các ngưỡng cảnh báo email (nếu subscription mới chưa thấy mục Budgets, chờ tối đa 48 giờ).
3. **Đăng ký các Resource Provider bắt buộc:**
   ```powershell
   foreach ($ns in @('Microsoft.Compute','Microsoft.Network','Microsoft.ManagedIdentity','Microsoft.KeyVault','Microsoft.DevTestLab')) {
     az provider register --namespace $ns
   }
   az provider list --query "[?namespace=='Microsoft.Compute' || namespace=='Microsoft.Network' || namespace=='Microsoft.ManagedIdentity' || namespace=='Microsoft.KeyVault' || namespace=='Microsoft.DevTestLab'].{Namespace:namespace, State:registrationState}" -o table
   ```
4. **Kiểm tra Region, Azure Policy, SKU và Quota tại `eastasia`:**
   ```powershell
   az account list-locations --query "[?name=='eastasia' || name=='southeastasia'].{Name:name, Display:displayName}" -o table
   az policy assignment list --scope "/subscriptions/$(az account show --query id -o tsv)" --query "[].{Name:displayName, Locations:parameters.listOfAllowedLocations.value}" -o table
   az vm list-skus --location eastasia --size Standard_B4as_v2 --all --query "[?resourceType=='virtualMachines'].{Name:name, Family:family, Restrictions:restrictions}" -o json
   az vm list-usage --location eastasia -o table | Select-String -Pattern "cores|Basv2|BS"
   ```

### Phân biệt 6 khái niệm thường gây nhầm lẫn trên Azure for Students

| Khái niệm | Ý nghĩa thực tế |
|---|---|
| **Region availability** | Region có xuất hiện trong subscription (`az account list-locations`). |
| **Azure Policy** | Chính sách `Allowed Resource Deployment Regions` ở cấp subscription/management group — một region có trong danh sách vẫn có thể bị Policy chặn tạo tài nguyên. |
| **SKU restrictions** | Giới hạn cụ thể của loại máy ảo (`Standard_B4as_v2`) theo subscription tại region đó (`NotAvailableForSubscription`). |
| **Regional vCPU quota** | Tổng số vCPU tối đa toàn region (`cores`, thường là 6 vCPU trên Azure for Students). |
| **VM family quota** | Hạn mức riêng theo họ máy ảo (`standardBasv2Family`, ví dụ 10 vCPU). |
| **Actual capacity availability** | Năng lực phần cứng thực tế tại datacenter tại thời điểm tạo/bật VM. |

---

## Phase 2 — Bootstrap GitHub Environment & Azure OIDC

Script `deploy/azure/bootstrap.ps1` chạy **idempotent** từ thư mục `homecare-api/`:
- Tái sử dụng Resource Group `rg-homecare-dev` sẵn có (dù metadata nằm ở `southeastasia`, tài nguyên vẫn triển khai tại `-Location eastasia`, không tạo lại RG).
- Tái sử dụng GitHub Environment `azure-dev` (giữ nguyên protection rules và secrets), giới hạn nhánh deploy là `main`.
- Phát hiện App Registration tạo thủ công (chỉ đọc, không sửa/xóa); phát hiện drift biến GitHub Environment và **bỏ qua nếu lệch giá trị** (chỉ ghi đè khi truyền `-Force` — **tránh dùng `-Force` trừ khi bạn chắc chắn muốn thay đổi giá trị cũ**).
- Hỗ trợ OIDC subject legacy (`repo:<owner>/<repo>:environment:azure-dev`) và immutable (`-UseImmutableOidc`: `repo:<owner>@<owner_id>/<repo>@<repo_id>:environment:azure-dev`).

```powershell
# Chạy từ thư mục homecare-api/
# 1. Xem trước toàn bộ thay đổi (không tạo hay sửa tài nguyên nào)
powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 -RoleScope infra -Location eastasia -WhatIf

# 2. Tạo Infrastructure Identity (Contributor phạm vi RG -> AZURE_INFRA_CLIENT_ID)
powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 `
  -RoleScope infra `
  -ResourceGroup rg-homecare-dev `
  -Location eastasia `
  -VmName vm-homecare-dev `
  -IdentityName id-homecare-infra-dev `
  -GitHubRepo homecare-api `
  -AllowedBranch main

# 3. Tạo API Deploy Identity (Virtual Machine Contributor trên VM + Key Vault Secrets Officer -> AZURE_CLIENT_ID)
powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 `
  -RoleScope api-deploy `
  -ResourceGroup rg-homecare-dev `
  -Location eastasia `
  -VmName vm-homecare-dev `
  -IdentityName id-homecare-api-deploy-dev `
  -GitHubRepo homecare-api `
  -AllowedBranch main

# 4. Tạo AI Deploy Identity cho homecare-ai-agent (dùng chung VM & Key Vault)
powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 `
  -RoleScope ai-deploy `
  -ResourceGroup rg-homecare-dev `
  -Location eastasia `
  -VmName vm-homecare-dev `
  -IdentityName id-homecare-ai-deploy-dev `
  -GitHubRepo homecare-ai-agent `
  -AllowedBranch main

# 5. Kiểm tra chỉ-đọc trước khi tạo hạ tầng
powershell -ExecutionPolicy Bypass -File .\deploy\azure\preflight.ps1 -Location eastasia
```

> **Lưu ý trước Phase 4:** Khi VM và Key Vault chưa tồn tại, các bước gán RBAC trên VM/Key Vault sẽ tự động ở trạng thái `[Skipped]`. Bạn bắt buộc chạy lại bước 3 và 4 ở [Phase 6](#phase-6--post-provision-bootstrap-bắt-buộc-vm--key-vault-rbac) sau khi Bicep tạo xong VM.

### Bảng GitHub Environment Variables & Secrets (`azure-dev`)

| Tên | Repository | Loại | Bắt buộc | Nguồn giá trị | Cách tạo | Thời điểm có |
|---|---|---|---|---|---|---|
| `AZURE_INFRA_CLIENT_ID` | `homecare-api` | Variable | Có | `clientId` của `id-homecare-infra-dev` | Tự động (`bootstrap.ps1 -RoleScope infra`) | Phase 2 |
| `AZURE_CLIENT_ID` | Cả 2 repo | Variable | Có | `clientId` của `id-homecare-{api,ai}-deploy-dev` | Tự động (`bootstrap.ps1 -RoleScope {api,ai}-deploy`) | Phase 2 |
| `AZURE_TENANT_ID` | Cả 2 repo | Variable | Có | Azure Tenant ID (`az account show`) | Tự động (`bootstrap.ps1`) | Phase 2 |
| `AZURE_SUBSCRIPTION_ID` | Cả 2 repo | Variable | Có | Azure Subscription ID (`az account show`) | Tự động (`bootstrap.ps1`) | Phase 2 |
| `AZURE_RESOURCE_GROUP` | Cả 2 repo | Variable | Có | `rg-homecare-dev` | Tự động (`bootstrap.ps1`) | Phase 2 |
| `AZURE_VM_NAME` | Cả 2 repo | Variable | Có | `vm-homecare-dev` | Tự động (`bootstrap.ps1`) | Phase 2 |
| `AZURE_LOCATION` | Cả 2 repo | Variable | Có | `eastasia` | Tự động (`bootstrap.ps1`) | Phase 2 |
| `AZURE_KEY_VAULT_NAME` | Cả 2 repo | Variable | Có (khi deploy) | Tên Key Vault do Bicep tạo | Tự động (`bootstrap.ps1` sau Phase 4) | Phase 6 |
| `AZURE_NOTIFICATION_EMAIL` | `homecare-api` | Variable | Tùy chọn | Email nhận cảnh báo trước khi tự tắt VM 22:00 | Thủ công (`gh variable set`) hoặc `-NotificationEmail` | Phase 2 / 4 |
| `AZURE_VM_SSH_PUBLIC_KEY` | `homecare-api` | **Secret** | Có (khi tạo VM) | Nội dung file `.pub` SSH Ed25519 | Thủ công (`gh secret set`) | Phase 3 |
| `AZURE_ENV_FILE` | Cả 2 repo (riêng) | **Secret** | Có (khi deploy) | Nội dung `deploy/azure/.env` của từng repo | Tự động (`sync-env.ps1`) | Phase 3 |

---

## Phase 3 — Cấu hình môi trường ứng dụng (`.env` & `sync-env.ps1`)

### Luồng giao nhận Secret thực tế (không tạo `.env` thủ công trên VM)

```text
Local deploy/azure/.env (gitignored)
  → sync-env.ps1 (gh secret set via stdin)
  → GitHub Environment Secret AZURE_ENV_FILE
  → GitHub Actions (az keyvault secret set --file)
  → Azure Key Vault (homecare-api-env)
  → VM System-Assigned Managed Identity (IMDS + HTTPS)
  → deploy.sh (validate + atomic mktemp/chmod 600/mv)
  → /opt/homecare/api/.env
  → Docker Compose
```

### Khởi tạo file `.env` cục bộ (không ghi đè file đã tồn tại)

```powershell
# Chạy từ thư mục homecare-api/
if (-not (Test-Path .\deploy\azure\.env)) {
  Copy-Item .\deploy\azure\.env.example .\deploy\azure\.env
}
```

### Tạo SSH Key (không ghi đè key sẵn có) & nạp `AZURE_VM_SSH_PUBLIC_KEY`

```powershell
$sshKey = "$env:USERPROFILE\.ssh\homecare_azure_ed25519"
if (-not (Test-Path $sshKey)) {
  ssh-keygen -t ed25519 -C "homecare-azure-dev" -f $sshKey
}
Get-Content "$sshKey.pub" | gh secret set AZURE_VM_SSH_PUBLIC_KEY --env azure-dev --repo Tanh1603/homecare-api
```

### Tạo các chuỗi bí mật nội bộ & GHCR Classic PAT

```powershell
# Tạo 3 chuỗi ngẫu nhiên 32 byte (hex) dùng cho EUREKA_PASSWORD, INTERNAL_GATEWAY_SECRET, INTERNAL_WORKLOAD_TOKEN
1..3 | ForEach-Object { -join ((1..32) | ForEach-Object { "{0:x2}" -f (Get-Random -Maximum 256) }) }
```

- **GHCR Private Images (`GHCR_READ_TOKEN`):** GitHub → **Settings → Developer settings → Personal access tokens → Tokens (classic)** → tạo **Classic PAT** chỉ với scope **`read:packages`** (GitHub personal-account GHCR packages yêu cầu Classic PAT cho `read:packages`).
- **Chuỗi PostgreSQL JDBC & ký tự đặc biệt:**
  - Dùng endpoint direct của Neon (không dùng `-pooler`) kèm `?sslmode=require` (ví dụ `jdbc:postgresql://<neon-host>/booking_db?sslmode=require&channel_binding=require`).
  - Nếu mật khẩu chứa ký tự đặc biệt (`@`, `:`, `/`, `%`, `#`) trong URI `REDIS_URL` / `RABBITMQ_URL`, cần **URL-encode** mật khẩu.
  - Script `deploy.sh` **không `source` file `.env` bằng Bash**, do đó các chuỗi chứa `&` hoạt động an toàn.
  - Với `FCM_CREDENTIALS_JSON`, chuyển JSON service account thành **1 dòng duy nhất** (minify) hoặc bỏ trống nếu tạm tắt push notification.

### Bảng tham chiếu đầy đủ các biến trong `deploy/azure/.env.example`

| Nhóm | Biến | Bắt buộc | Nguồn / Mục đích | Dùng lại DEV? | Khi đổi cần |
|---|---|---|---|---|---|
| **Domain & GHCR** | `HOMECARE_DOMAIN` | Có | FQDN VM (`homecare-api-uit.eastasia.cloudapp.azure.com`) cho Caddy HTTPS | Tạo theo VM | `sync-env` + Redeploy |
| | `GHCR_OWNER`, `GHCR_USERNAME`, `GHCR_READ_TOKEN` | Có | Chủ repo (chữ thường), user GitHub & Classic PAT `read:packages` | Mới | `sync-env` + Redeploy |
| | `BACKEND_IMAGE_TAG` | Có | Tag bất biến `sha-<12>` (workflow tự truyền ghi đè khi deploy) | Tự động | Không cần sửa tay |
| **Eureka & Nội bộ** | `EUREKA_ENABLED`, `EUREKA_USERNAME`, `EUREKA_PASSWORD` | Có | Bật Eureka và xác thực Basic Auth nội bộ | Mới | `sync-env` + Redeploy |
| | `INTERNAL_GATEWAY_SECRET` | Có | Bí mật xác thực Gateway → Services & **phải khớp `AI_GATEWAY_SECRET`** | Mới | `sync-env` cả 2 repo + Redeploy |
| | `INTERNAL_WORKLOAD_TOKEN` | Có | Token xác thực gRPC nội bộ giữa 7 Java services | Mới | `sync-env` + Redeploy |
| | `HOMECARE_SECURITY_ENFORCE_GATEWAY`, `AUTH_BLACKLIST_FAIL_CLOSED` | Có | Bật `true` để chặn truy cập bỏ qua Gateway & fail-closed JWT blacklist | Giữ `true` | `sync-env` + Redeploy |
| **Neon PostgreSQL** | `HOUSEHOLD_DB_URL/USER/PASSWORD`, `PROVIDER_DB_*`, `BOOKING_DB_*`, `COMMERCE_DB_*`, `REVIEW_DB_*`, `NOTIFICATION_DB_*`, `MEDIA_DB_*` | Có | Direct JDBC SSL URL và tài khoản cho 7 DB độc lập trên Neon | Dùng lại Neon DEV | `sync-env` + Redeploy |
| **HikariCP & Flyway** | `FLYWAY_ENABLED`, `JPA_DDL_AUTO`, `HIKARI_MIN_IDLE`, `HIKARI_IDLE_TIMEOUT_MS`, `HIKARI_MAX_LIFETIME_MS`, `*_DB_POOL_MAX` | Khuyến nghị | Giữ `FLYWAY_ENABLED=true`, `JPA_DDL_AUTO=validate`, pool nhỏ (`2..5`, `min-idle=0`) tiết kiệm compute Neon | Mặc định sẵn | `sync-env` + Redeploy |
| **Redis & RabbitMQ** | `REDIS_URL`, `RABBITMQ_URL` | Có | Aiven Redis TLS (`rediss://...`) & CloudAMQP (`amqps://...`) | Dùng lại DEV | `sync-env` + Redeploy |
| **Supabase Auth & Storage** | `SUPABASE_URL`, `SUPABASE_SECRET_KEY`, `SUPABASE_JWKS_URI`, `SUPABASE_JWT_ISSUER`, `SUPABASE_JWT_AUDIENCE` | Có | Project URL, Service Role key, JWKS & Issuer | Dùng lại DEV | `sync-env` + Redeploy |
| | `SUPABASE_ORGANIZATION_ROLE_ID`, `SUPABASE_TECHNICIAN_ROLE_ID`, `MEDIA_PUBLIC_BUCKET`, `MEDIA_STAGING_BUCKET` | Tùy chọn | Role UUID & tên bucket Supabase Storage | Dùng lại DEV | `sync-env` + Redeploy |
| **VNPAY & Commerce** | `VNPAY_TMN_CODE`, `VNPAY_HASH_SECRET`, `VNPAY_PAY_URL`, `VNPAY_RETURN_URL`, `VNPAY_REFUND_ENABLED`, `COMMERCE_*` | Có | Thông số merchant VNPAY Sandbox & cờ COD/hoàn trả | Dùng lại DEV | `sync-env` + Redeploy |
| **Firebase FCM** | `FCM_CREDENTIALS_JSON`, `FCM_CREDENTIALS_PATH` | Tùy chọn | JSON 1 dòng hoặc đường dẫn file service account | Dùng lại DEV | `sync-env` + Redeploy |
| **CORS & JVM** | `CORS_ALLOWED_ORIGINS` | Có | Danh sách origin Web Portal cách nhau bằng dấu phẩy | Cập nhật domain Web | `sync-env` + Redeploy |
| | `JAVA_TOOL_OPTIONS` | Khuyến nghị | `-XX:+UseSerialGC -Xms128m -Xmx384m -XX:MaxMetaspaceSize=256m -XX:+ExitOnOutOfMemoryError` | Mặc định sẵn | `sync-env` + Redeploy |
| **Polling / Outbox** | `BOOKING_OUTBOX_POLL_MS`, `COMMERCE_OUTBOX_POLL_MS`, `REVIEW_OUTBOX_POLL_MS`, `ORGANIZATION_OUTBOX_POLL_MS`, `BOOKINGS_RECOVERY_POLL_MS`, `ASSIGNMENT_OFFER_SWEEP_POLL_MS`, `BOOKING_ACCEPTANCE_TIMER_POLL_MS`, `BOOKING_WARRANTY_CLAIM_SLA_POLL_MS`, `DISPUTE_SLA_POLL_MS`, `SERVICE_REQUEST_TTL_POLL_MS`, `ORDERS_EXPIRY_POLL_MS`, `MAINTENANCE_POLL_MS`, `MEDIA_RECONCILE_POLL_MS`, `MEDIA_CLEANUP_POLL_MS` | Tùy chọn | Giãn nhịp polling DEV giảm số lần đánh thức Neon | Mặc định sẵn | `sync-env` + Redeploy |

### Kiểm tra Docker Compose cục bộ (không in secret) & đồng bộ lên GitHub Secret

```powershell
# Kiểm tra cú pháp Compose bằng file .env cục bộ (config -q không in giá trị biến)
docker compose --env-file .\deploy\azure\.env -f .\deploy\azure\compose.azure.yml config -q

# Kiểm tra & đẩy lên GitHub Environment Secret AZURE_ENV_FILE
powershell -ExecutionPolicy Bypass -File .\deploy\azure\sync-env.ps1 -WhatIf
powershell -ExecutionPolicy Bypass -File .\deploy\azure\sync-env.ps1
```

---

## Phase 4 — Khởi tạo hạ tầng Azure (Bicep)

> **Cảnh báo chi phí:** Lệnh `az deployment group create` (hoặc workflow `Azure Infrastructure` với `mode=apply`) là thao tác **đầu tiên tạo tài nguyên phát sinh chi phí** trên Azure (VM `Standard_B4as_v2`, OS Disk 64 GiB Standard SSD, Standard Static Public IP). Luôn chạy `what-if` trước.

### Cách A — Chạy qua GitHub Actions (Khuyến nghị)

1. Đặt biến email cảnh báo auto-shutdown (tùy chọn):
   ```powershell
   gh variable set AZURE_NOTIFICATION_EMAIL --env azure-dev --repo Tanh1603/homecare-api --body "<your-email>"
   ```
2. Chạy workflow **`Azure Infrastructure`** với `mode=what-if`, `dns_label=homecare-api-uit`, `allowed_ssh_cidr=""`:
   ```powershell
   gh workflow run "Azure Infrastructure" --repo Tanh1603/homecare-api -f mode=what-if -f dns_label=homecare-api-uit -f allowed_ssh_cidr=""
   gh run watch --repo Tanh1603/homecare-api
   ```
3. Sau khi rà soát `what-if`, chạy lại với `mode=apply`:
   ```powershell
   gh workflow run "Azure Infrastructure" --repo Tanh1603/homecare-api -f mode=apply -f dns_label=homecare-api-uit -f allowed_ssh_cidr=""
   gh run watch --repo Tanh1603/homecare-api
   ```

### Cách B — Chạy cục bộ bằng Azure CLI

```powershell
az bicep build --file .\deploy\azure\main.bicep --stdout | Out-Null
az bicep lint --file .\deploy\azure\main.bicep

$env:AZURE_LOCATION = "eastasia"
$env:AZURE_DNS_LABEL = "homecare-api-uit"
$env:AZURE_ALLOWED_SSH_CIDR = ""
$env:AZURE_VM_SSH_PUBLIC_KEY = (Get-Content "$env:USERPROFILE\.ssh\homecare_azure_ed25519.pub" -Raw).Trim()
$env:AZURE_NOTIFICATION_EMAIL = "<your-email>"

az deployment group what-if --resource-group rg-homecare-dev --parameters .\deploy\azure\main.bicepparam
az deployment group create --resource-group rg-homecare-dev --parameters .\deploy\azure\main.bicepparam
```

### Xác minh tài nguyên sau khi provision

```powershell
az vm show --resource-group rg-homecare-dev --name vm-homecare-dev --show-details --query "{Name:name, Location:location, Size:hardwareProfile.vmSize, PowerState:powerState, PublicIP:publicIps, FQDN:fqdns}" -o table
az keyvault list --resource-group rg-homecare-dev --query "[].{Name:name, Location:location, Rbac:properties.enableRbacAuthorization}" -o table
az network nsg rule list --resource-group rg-homecare-dev --nsg-name nsg-homecare-dev --query "[].{Name:name, Port:destinationPortRange, Access:access, Source:sourceAddressPrefix}" -o table
az vm auto-shutdown show --resource-group rg-homecare-dev --name vm-homecare-dev --query "{Status:status, Time:dailyRecurrence.time, TimeZone:timeZoneId}" -o table
Resolve-DnsName homecare-api-uit.eastasia.cloudapp.azure.com
```

---

## Phase 5 — Kiểm tra Cloud-init, Docker & khắc phục `pipefail`

Kiểm tra trạng thái khởi tạo trên VM qua Azure VM Run Command (không cần mở SSH):

```powershell
az vm run-command invoke `
  --resource-group rg-homecare-dev `
  --name vm-homecare-dev `
  --command-id RunShellScript `
  --scripts "cloud-init status --long; docker --version; docker compose version; systemctl is-active docker; docker network inspect homecare-network --format '{{.Name}}'; ls -ld /opt/homecare /opt/homecare/api /opt/homecare/ai-agent"
```

### Khắc phục sự cố `set: Illegal option -o pipefail` trên VM đã provision từ bản cũ

- **Nguyên nhân:** `runcmd` dạng chuỗi trong `cloud-init.yml` chạy qua `/bin/sh` (`dash` trên Ubuntu 24.04), không hỗ trợ `set -o pipefail` của Bash. Bản `cloud-init.yml` hiện tại đã sửa sang POSIX `set -eu`.
- **Khôi phục an toàn trên VM đã tồn tại (không xóa VM, không chạy `cloud-init clean`, không thay disk):**
  ```powershell
  az vm run-command invoke `
    --resource-group rg-homecare-dev `
    --name vm-homecare-dev `
    --command-id RunShellScript `
    --scripts "bash /var/lib/cloud/instance/scripts/runcmd && docker --version && docker compose version && docker network inspect homecare-network --format '{{.Name}}'"
  ```
- **Lưu ý:** Sau khi chạy khôi phục thủ công thành công, `cloud-init status` vẫn có thể giữ trạng thái lỗi cũ trong log (`/var/log/cloud-init-output.log`). Chỉ cần `docker`, `docker compose`, `systemctl is-active docker`, `homecare-network` và `/opt/homecare/{api,ai-agent}` hoạt động đúng là VM đã sẵn sàng.

---

## Phase 6 — Post-provision Bootstrap bắt buộc (VM & Key Vault RBAC)

Sau khi Bicep tạo xong VM và Key Vault, **bắt buộc** chạy lại `bootstrap.ps1` cho cả 2 repo (bằng tài khoản Azure CLI quản trị) để gán quyền trên VM & Key Vault và ghi biến `AZURE_KEY_VAULT_NAME`:

```powershell
powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 -RoleScope api-deploy -Location eastasia
powershell -ExecutionPolicy Bypass -File .\deploy\azure\bootstrap.ps1 -RoleScope ai-deploy -Location eastasia
powershell -ExecutionPolicy Bypass -File .\deploy\azure\preflight.ps1 -Location eastasia
```

### Phân quyền RBAC kết quả & lưu ý bảo mật trên VM/Key Vault dùng chung

- `id-homecare-infra-dev` → `Contributor` trên `rg-homecare-dev` (không cấp `Owner`).
- `id-homecare-api-deploy-dev` → `Virtual Machine Contributor` trên `vm-homecare-dev` + `Key Vault Secrets Officer` trên Key Vault.
- `id-homecare-ai-deploy-dev` → `Virtual Machine Contributor` trên `vm-homecare-dev` + `Key Vault Secrets Officer` trên Key Vault.
- VM System-Assigned Managed Identity → `Key Vault Secrets User` trên Key Vault.
- **Hàm ý bảo mật:** Mô hình 1 VM + 1 Key Vault dùng chung tối ưu cho DEV/KLTN (1 nhóm phát triển) nhưng **không tạo cách ly tuyệt đối giữa 2 repository** (cả 2 deploy identity đều có quyền chạy Run Command trên cùng VM và ghi secret trên cùng Key Vault). Khi lên Production nhiều nhóm độc lập, cần tách Key Vault/VM riêng.

---

## Phase 7 — Triển khai ứng dụng lần đầu (First Application Deployment)

### Thứ tự triển khai khuyến nghị

1. **Triển khai `homecare-api` trước** (tạo Caddy HTTPS, Eureka, API Gateway và 7 Java microservices mà `homecare-ai-agent` cần gọi qua `http://gateway:8080`).
2. **Triển khai `homecare-ai-agent` sau** (xem [Phase 8](#phase-8--triển-khai-ai-agent-homecare-ai-agent)).

### Các bước thực hiện và giám sát

```powershell
# 1. Kiểm tra CI trên PR #46
gh pr checks 46 --repo Tanh1603/homecare-api

# 2. Sau khi merge PR #46 vào main, lấy commit SHA và tag ảnh tương ứng (sha-<12>)
$sha = gh api repos/Tanh1603/homecare-api/commits/main --jq ".sha"
Write-Host "Commit: $sha | Expected image tag: sha-$($sha.Substring(0,12))"

# 3. Theo dõi chuỗi tự động: API CI -> Publish Backend Images (GHCR) -> Deploy API to Azure DEV
gh run list --repo Tanh1603/homecare-api --limit 5
gh run watch --repo Tanh1603/homecare-api

# 4. Kiểm tra các package đã xuất bản lên GHCR
gh api user/packages?package_type=container --jq ".[].name" | Select-String "homecare-"
```

> **Tránh kích hoạt deploy trùng lặp:** Khi merge vào `main`, `API CI` tự động kích hoạt `Publish Backend Images (GHCR)`, và workflow này tự gọi `Deploy API to Azure DEV` (`workflow_call`). Chỉ chạy tay `gh workflow run` khi cần deploy lại hoặc chạy thủ công:
> ```powershell
> # Chạy publish + deploy thủ công (tùy chọn)
> gh workflow run "Publish Backend Images (GHCR)" --repo Tanh1603/homecare-api -f deploy_after_publish=true
> # Hoặc deploy 1 tag ảnh đã publish sẵn
> gh workflow run "Deploy API to Azure DEV" --repo Tanh1603/homecare-api -f action=deploy -f backend_image_tag=sha-<12-hex>
> ```

### Xác minh container, Flyway, Caddy TLS sau khi workflow hoàn tất

```powershell
az vm run-command invoke `
  --resource-group rg-homecare-dev `
  --name vm-homecare-dev `
  --command-id RunShellScript `
  --scripts "docker compose --env-file /opt/homecare/api/.env -f /opt/homecare/api/compose.azure.yml ps && bash /opt/homecare/api/healthcheck.sh"

# Kiểm tra HTTPS công khai từ máy Windows
curl.exe -fsS https://homecare-api-uit.eastasia.cloudapp.azure.com/healthz
curl.exe -s -o NUL -w "%{http_code}\n" https://homecare-api-uit.eastasia.cloudapp.azure.com/actuator/health
```

*(Kết quả kỳ vọng: `/healthz` trả `200` với nội dung `ok`; `/actuator/health` trả `403` do Caddy chặn từ internet.)*

### Bảng xử lý sự cố thường gặp khi triển khai lần đầu

| Sự cố | Nguyên nhân phổ biến | Cách xử lý |
|---|---|---|
| `CI` fail | Lỗi biên dịch / unit test Java | Xem log `gh run view <run-id> --log-failed`, sửa trên nhánh PR |
| `OIDC login` fail (`AADSTS700213`) | `AZURE_CLIENT_ID` lệch hoặc repo dùng immutable OIDC subject (`repo:<owner>@<owner_id>/<repo>@<repo_id>:environment:azure-dev`) nhưng Azure chỉ có legacy credential | Chạy `bootstrap.ps1 -RoleScope <scope> -Location eastasia -UseImmutableOidc` (tự tạo credential `-immutable` không ghi đè bản cũ) rồi chạy lại `preflight.ps1` |
| VM đang `deallocated` | Workflow tự bỏ qua để bảo vệ credit | Chạy `az vm start --resource-group rg-homecare-dev --name vm-homecare-dev` rồi chạy lại `Deploy API to Azure DEV` |
| Key Vault trả `403` | Chưa chạy Post-provision bootstrap (Phase 6) | Chạy lại `bootstrap.ps1 -RoleScope api-deploy -Location eastasia` |
| GHCR trả `unauthorized` | `GHCR_READ_TOKEN` sai hoặc dùng Fine-grained PAT | Tạo Classic PAT có `read:packages`, cập nhật `.env` và chạy `sync-env.ps1` |
| Thiếu image tag | Tag `sha-<12>` chưa được publish | Kiểm tra workflow `Publish Backend Images (GHCR)` đã pass |
| Flyway migration fail | Sai URL Neon hoặc thiếu quyền/schema lệch | Xem `docker logs <service> --tail 100`; không tự bật `ddl-auto=update` |
| Gateway trả `503` cho `lb://` | Service chưa kịp đăng ký Eureka (~30–60s đầu) | Kiểm tra `docker logs discovery-service` và `api-gateway` |
| Caddy lỗi cấp TLS | DNS chưa trỏ về IP VM hoặc port `80`/`443` bị chặn | Kiểm tra `Resolve-DnsName` và `docker logs caddy --tail 100` |
| Azure Run Command `409 Conflict` | Deploy API và AI chạy trùng thời điểm | Workflow tự retry có giới hạn (`20s → 40s → 80s`, tối đa 4 lần); nếu vẫn hết lượt thì re-run |

---

## Phase 8 — Triển khai AI Agent (`homecare-ai-agent`)

Sau khi 10 container của `homecare-api` đã `healthy`, tiếp tục triển khai độc lập `homecare-ai-agent` theo hướng dẫn đầy đủ tại **`homecare-ai-agent/deploy/azure/README.md`**.

- **Cấu hình dùng chung bắt buộc phải khớp giữa 2 repo:** `INTERNAL_GATEWAY_SECRET` ↔ `AI_GATEWAY_SECRET`, `REDIS_URL` ↔ `AI_REDIS_URL`, `RABBITMQ_URL` ↔ `AI_RABBITMQ_URL`, `SUPABASE_JWT_ISSUER/AUDIENCE/JWKS_URI` ↔ `AI_JWT_ISSUER/AUDIENCE/JWKS_URL`.
- **Kiểm tra kết nối 2 chiều Gateway ↔ AI trên `homecare-network`:**
  ```powershell
  az vm run-command invoke `
    --resource-group rg-homecare-dev `
    --name vm-homecare-dev `
    --command-id RunShellScript `
    --scripts "docker exec api-gateway curl -fsS http://ai-api:8000/ready && echo '' && docker exec homecare-ai-api python -c \"import urllib.request; print(urllib.request.urlopen('http://gateway:8080/actuator/health', timeout=5).status)\""
  ```

---

## Phase 9 — Kiểm thử tích hợp & Smoke Test sau triển khai

Các endpoint thực tế đã xác minh từ `services/gateway-service/src/main/resources/application.yml`:

| Nhóm chức năng | Endpoint qua API Gateway (`https://homecare-api-uit.eastasia.cloudapp.azure.com`) | Ghi chú |
|---|---|---|
| Caddy & Gateway | `GET /healthz` (`200 ok`), `GET /actuator/health` (`403` từ internet) | Internal actuator kiểm tra trong container |
| Danh mục dịch vụ | `GET /api/v1/service-categories`, `GET /api/v1/services` | Public catalog |
| Hộ gia đình & Thiết bị | `/api/v1/households/**`, `/api/v1/devices/**`, `/api/v1/maintenance-schedules/**` | Yêu cầu Supabase JWT |
| Tổ chức & KTV | `/api/v1/organizations/**`, `/api/v1/providers/**`, `/api/v1/technicians/**` | Yêu cầu Supabase JWT |
| Đặt dịch vụ & Báo giá | `/api/v1/bookings/**`, `/api/v1/service-requests/**`, `/api/v1/disputes/**` | Yêu cầu Supabase JWT |
| Thương mại & VNPAY | `/api/v1/products/**`, `/api/v1/orders/**`, `GET /api/v1/payments/vnpay/ipn` | IPN URL trên cổng `sandbox.vnpayment.vn` |
| Media & Thông báo | `/api/v1/media/**`, `/api/v1/notifications/**`, `/api/v1/notification-devices/**` | Supabase Storage & FCM |
| AI Agent (SSE) | `/api/v1/ai/**` | Caddy cấu hình `flush_interval -1`, timeout `300s` |

### Cấu hình Client kết nối Azure DEV

- **Web Portal (`homecare-web`):** `NEXT_PUBLIC_API_BASE_URL=https://homecare-api-uit.eastasia.cloudapp.azure.com/api/v1` (và thêm origin Web vào `CORS_ALLOWED_ORIGINS` của API).
- **Android (`homecare-mobile/.env`):** `API_BASE_URL=https://homecare-api-uit.eastasia.cloudapp.azure.com/api/v1/` (mobile tự truyền `homecare://payment-result` cho VNPAY).
- **VNPAY Sandbox IPN:** `https://homecare-api-uit.eastasia.cloudapp.azure.com/api/v1/payments/vnpay/ipn`.

### Checklist Smoke Test trước khi chạy bộ QA01–QA56

- [ ] `GET /healthz` trả `200 ok`, `GET /actuator/health` trả `403`.
- [ ] `GET /api/v1/service-categories` và `GET /api/v1/products` trả dữ liệu từ Neon.
- [ ] Đăng nhập Supabase JWT gọi thành công `/api/v1/households` và `/api/v1/organizations`.
- [ ] Tạo booking/order thử nghiệm xác minh outbox RabbitMQ + JWT blacklist Redis hoạt động.
- [ ] Upload 1 ảnh qua `/api/v1/media/**` lên Supabase Storage thành công.
- [ ] Gửi 1 hội thoại AI qua `/api/v1/ai/**` nhận SSE stream và tool call tới Gateway thành công.

---

## Phase 10 — Quy trình triển khai các lần tiếp theo

- **Thay đổi code Backend:** Feature branch → PR → `API CI` pass → Merge `main` → tự động `Publish Backend Images (GHCR)` → tự động `Deploy API to Azure DEV` (không ảnh hưởng `homecare-ai-agent`).
- **Thay đổi code AI:** Merge `main` trên `homecare-ai-agent` (không ảnh hưởng `homecare-api`).
- **Thay đổi biến môi trường / secret:** Sửa `deploy/azure/.env` cục bộ → chạy `.\deploy\azure\sync-env.ps1` → chạy lại `Deploy API to Azure DEV` với tag ảnh hiện tại (hoặc merge commit mới).
- **Khi VM đang `deallocated`:** Workflow tự bỏ qua an toàn; sau khi `az vm start`, chạy `workflow_dispatch` trên `Deploy API to Azure DEV` với `action=deploy` và `backend_image_tag=sha-<12>` để triển khai bản bị bỏ lỡ.

---

## Phase 11 — Giám sát, Rollback & Khôi phục sự cố

### Giám sát tài nguyên & log trên VM

```powershell
az vm run-command invoke `
  --resource-group rg-homecare-dev `
  --name vm-homecare-dev `
  --command-id RunShellScript `
  --scripts "docker ps --format 'table {{.Names}}\t{{.Status}}' && docker stats --no-stream --format 'table {{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}' && df -h / && cat /opt/homecare/api/releases/current.env"
```

### Rollback (thủ công, chỉ lùi image — KHÔNG downgrade database)

Rollback trong HomeCare là **thủ công có xác nhận** (`rollback.sh` đọc `/opt/homecare/api/releases/previous.env` và yêu cầu `CONFIRM_SCHEMA_COMPAT=true`). **Rollback image không bao giờ tự lùi Flyway migration trên Neon** — cần kiểm tra tính tương thích ngược của schema và backup/PITR trên Neon Console trước khi chạy:

```powershell
gh workflow run "Deploy API to Azure DEV" --repo Tanh1603/homecare-api -f action=rollback -f confirm_schema_compat=true
```

- **Khôi phục sau khi VM khởi động lại:** Các container có `restart: unless-stopped` và Docker daemon bật `live-restore: true`, tự khởi động lại cùng chứng chỉ TLS trong volume `caddy_data`.

---

## Phase 12 — Quản trị chi phí & Vận hành Demo

```powershell
# Bật VM trước buổi test / demo / bảo vệ
az vm start --resource-group rg-homecare-dev --name vm-homecare-dev

# Kiểm tra trạng thái VM
az vm show --resource-group rg-homecare-dev --name vm-homecare-dev --show-details --query powerState -o tsv

# Tắt hẳn (deallocate) ngay sau khi dùng xong để ngừng phí Compute
az vm deallocate --resource-group rg-homecare-dev --name vm-homecare-dev
```

- **Lưu ý tính phí:** Không dùng `sudo shutdown now` trong Ubuntu (`Stopped (Allocated)` vẫn tính phí Compute). Luôn dùng `az vm deallocate`. Khi VM deallocate, OS Disk 64 GiB và Standard Public IP vẫn có thể phát sinh chi phí nhỏ.
- **Auto-shutdown tự động:** Đã cấu hình bằng Bicep lúc **22:00 (`SE Asia Standard Time`, UTC+7)** hàng ngày.
- **Checklist trước demo:** `az vm start` → đợi ~60s → kiểm tra `healthz` & 12 container → xác nhận VNPAY IPN & AI stream.
- **Checklist sau demo:** Chụp log/minh chứng nếu cần → `az vm deallocate` → kiểm tra Cost Analysis sau 24 giờ.

### Dọn dẹp toàn bộ tài nguyên (Tùy chọn — CHỈ thực hiện sau khi hoàn tất bảo vệ KLTN)

> **Cảnh báo phá hủy:** Lệnh sau xóa vĩnh viễn toàn bộ VM, Disk, Public IP, Key Vault và Managed Identities trong `rg-homecare-dev` (không ảnh hưởng Neon/Supabase/Aiven/CloudAMQP).
> ```powershell
> az group delete --name rg-homecare-dev --yes --no-wait
> ```
