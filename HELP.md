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
