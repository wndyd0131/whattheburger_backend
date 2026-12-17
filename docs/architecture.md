# 시스템 아키텍처
## 시스템 아키텍처
![System Architecture.drawio.png](System_Architecture.drawio.png)

## 서비스 구조
flowchart LR
USER[사용자]

    subgraph CLIENT[Client]
        WEB[React Web]
    end

    subgraph AWS[AWS]
        NGINX[Nginx<br/>Reverse Proxy]

        subgraph BACKEND[Spring Boot Backend]
            API[REST API]
            AUTH[Authentication]
            USER_MOD[User]
            CART[Cart]
            ORDER[Order / Order Session]
            CHECKOUT[Checkout]
            INVENTORY[Inventory]
            PRODUCT[Product]
            STORE[Store]
            WS[WebSocket<br/>Order Tracking]
        end

        MYSQL[(MySQL)]
        REDIS[(Redis)]
        S3[(AWS S3)]
    end

    STRIPE[Stripe]
    MAPBOX[Mapbox API]

    USER --> WEB
    WEB -->|HTTPS / REST| NGINX
    WEB <-->|WebSocket| NGINX

    NGINX --> API
    NGINX <--> WS

    API --> AUTH
    API --> USER_MOD
    API --> CART
    API --> ORDER
    API --> CHECKOUT
    API --> PRODUCT
    API --> STORE

    CHECKOUT --> ORDER
    ORDER --> INVENTORY
    WS --> ORDER

    AUTH --> MYSQL
    USER_MOD --> MYSQL
    PRODUCT --> MYSQL
    STORE --> MYSQL
    INVENTORY --> MYSQL
    ORDER -->|Order / CheckoutAttempt| MYSQL
    CHECKOUT -->|결제 처리 상태| MYSQL

    CART --> REDIS
    ORDER -->|Order Session| REDIS

    PRODUCT --> S3
    STORE -->|이동 거리 및 시간| MAPBOX

    CHECKOUT -->|결제 세션 생성 및 환불| STRIPE
    STRIPE -->|Webhook| NGINX

## 서비스 저장소
```mermaid
flowchart TB
    APP[Spring Boot]

    MYSQL[(MySQL<br/>회원 · 매장 · 상품 · 주문 · 재고)]
    REDIS[(Redis<br/>장바구니 · 주문 세션 · 결제 세션)]
    S3[(S3<br/>상품 이미지)]

    APP --> MYSQL
    APP --> REDIS
    APP --> S3
```