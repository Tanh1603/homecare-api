# 0. Bật hạ tầng PostgreSQL / Redis / RabbitMQ

./dev.sh infra

# 1. Chạy một service trực tiếp trên terminal

## Ctrl+C để dừng

./dev.sh booking
./dev.sh provider
./dev.sh gateway

# 2. Chạy background

./dev.sh booking --background
./dev.sh booking -b

## Chạy nhóm service

./dev.sh provider household booking gateway

# 3. Chạy tất cả 7 service

./dev.sh all

# 4. Mở terminal riêng để theo dõi từng service

./dev.sh all --new-window

# 5. Chạy lại không cần build

./dev.sh all --no-build

## Chạy một service background không cần build

./dev.sh booking -b --no-build

# 6. Kiểm tra trạng thái

./dev.sh status

# 7. Xem log

./dev.sh logs booking
./dev.sh logs booking -f
./dev.sh logs booking -f -n 100

# 8. Dừng service

./dev.sh stop booking
./dev.sh stop booking gateway
./dev.sh stop all

# 9. Dừng hạ tầng

./dev.sh infra-stop

# 10. Sử dụng file môi trường riêng

./dev.sh all --env-file .env.dev

# 11. Xem hướng dẫn

./dev.sh --help

# Tham số CLI

| Viết tắt | Tham số đầy đủ | Chức năng                |
| ---------- | ------------------- | -------------------------- |
| -b         | --background        | Chạy background           |
| -B         | --no-build          | Bỏ qua build              |
| -w         | --new-window        | Mở terminal theo dõi log |
| -e         | --env-file          | Chọn file môi trường   |
| -f         | --follow            | Theo dõi log realtime     |
| -n         | --lines             | Số dòng log              |
| -h         | --help              | Hướng dẫn               |

# 12. Build & chạy Docker với `compose.app.yml` và Centralized Env Profiles

`Dockerfile` đóng gói trực tiếp JAR build ở local và `compose.app.yml` hỗ trợ `--env-file` với 3 profile tập trung tại root: `.env.dev`, `.env.test`, `.env.prod` (copy từ `.env.{dev,test,prod}.example`, xem chi tiết trong `README.md`):

```powershell
# 1. Copy template env (không commit file .env thật)
Copy-Item .env.dev.example .env.dev

# 2. Build JAR trên máy (cả repo hoặc riêng 1 service)
Set-Location c:\Projects\homecare\homecare-api
.\gradlew.bat bootJar --no-daemon
# Hoặc chỉ 1 service:
.\gradlew.bat :services:provider-service:bootJar --no-daemon

# 3. Chạy toàn bộ stack với compose.app.yml
docker compose --env-file .env.dev -f compose.app.yml up -d --build
# Hoặc build lại 1 service:
docker compose --env-file .env.dev -f compose.app.yml up -d --build provider-service
```

> Đổi môi trường bằng cách thay `--env-file .env.test` hoặc `--env-file .env.prod`. Docker Compose chỉ đọc biến từ `--env-file` để tránh rò rỉ biến DEV từ `./services/<service>/.env` sang TEST/PROD; còn `./dev.sh` vẫn tiếp tục dùng `./services/<service>/.env` như cũ.
