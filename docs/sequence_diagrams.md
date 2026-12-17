# 요청 흐름
## 1. 매장 불러오기
```mermaid
sequenceDiagram
    autonumber

    actor User
    participant React
    participant StoreProductService
    participant StoreService
    participant MapBoxAPI

    User->>React: Click "Menu"

    alt Store cookie exists
        React->>StoreProductService: GET /store/{storeId}/category/product
        StoreProductService-->>React: Product list
        React-->>User: Display menu page

    else Store cookie does not exist
        React-->>User: Display store selection page

        User->>React: Input location

        React->>StoreService: GET /store/nearby
        StoreService-->>React: Nearby stores

        React->>MapBoxAPI: Request map (latitude, longitude)
        MapBoxAPI-->>React: Map component

        React-->>User: Display nearby stores

        User->>React: Click "Select"

        React->>StoreProductService: GET /store/{storeId}/category/product
        StoreProductService-->>React: Product list

        React-->>User: Display menu page
    end
```
## 2. 장바구니 담기
```mermaid
sequenceDiagram

    actor User
    participant React
    participant StoreProductService
    participant CartService
    participant CartSessionStorage
    participant CartValidator
    participant CartCalculator
    autonumber

    User->>React: Select category
    React->>StoreProductService: GET /store/{storeId}/category/product
    StoreProductService-->>React: StoreProduct list
    React-->>User: Display menu by category

    User->>React: Select item
    React->>StoreProductService: GET /store/{storeId}/product/{storeProductId}
    StoreProductService-->>React: StoreProduct
    React-->>User: Display product details

    opt Modify menu
        User->>React: Modify options
        React->>React: dispatchRoot()

        User->>React: Modify option traits
        React->>React: dispatchRoot()
    end

    User->>React: Click "Add to Bag"

    React->>CartService: POST /store/{storeId}/cart

    CartService->>CartSessionStorage: load()
    CartSessionStorage-->>CartService: Cart




    CartService->>CartValidator: validate()
    CartValidator-->>CartService: ValidatedCart

    CartService->>CartCalculator: calculateTotalPrice()
    CartCalculator-->>CartService: CalculatedCart

    CartService->>CartSessionStorage: save()
    CartService-->>React: Cart
    React-->>User: Product added to bag
```

## 3. 주문 세션 및 결제 요청
```mermaid
sequenceDiagram
    participant User as Client
    participant API as Spring Boot
    participant Redis as Redis
    participant DB as MySQL
    participant Stripe as Stripe

    Note over User,Stripe: 주문 생성 및 결제
    User->>API: POST order-session (장바구니 → 주문 세션)
    API->>Redis: 장바구니 조회
    API->>Redis: 주문 세션 저장
    User->>API: POST checkout
    API->>Redis: 주문 세션 조회
    API->>DB: CheckoutAttempt 저장
    API-->>User: 결제 URL
    User->>Stripe: 결제 완료

    Note over User,Stripe: Webhook 처리
    Stripe->>API: checkout.session.completed
    API->>DB: CheckoutAttempt 조회 (lock)
    API->>DB: 재고 차감 + 주문 생성
    API-->>Stripe: 200 OK
```

## 4. 주문 처리
```mermaid
sequenceDiagram
    participant Stripe
    participant API as Spring Boot
    participant DB as MySQL

    Stripe->>API: checkout.session.completed
    Note over API,DB: 트랜잭션 시작
    API->>DB: CheckoutAttempt FOR UPDATE

    alt 이미 PAID / REFUNDED / REFUND_PENDING
        Note over API: 주문 처리 생략
    else PENDING
        API->>API: 재고 검증 및 주문 처리
        alt 재고 충분
            API->>DB: 재고 차감 및 주문 저장
            API->>DB: CheckoutAttempt → PAID
        else 재고 부족
            API->>DB: CheckoutAttempt → REFUND_PENDING
        end
    end

    Note over API,DB: 트랜잭션 커밋
    API->>DB: CheckoutAttempt 재조회

    opt REFUND_PENDING
        API->>Stripe: 환불 API 요청
        Stripe-->>API: 환불 성공
        API->>DB: CheckoutAttempt → REFUNDED
    end

    API-->>Stripe: 200 OK
```

## 5. 실시간 주문 상태 조회
```mermaid
sequenceDiagram
    autonumber

    participant CheckoutService
    actor User
    participant React
    participant OrderTrackingWebSocketHandler
    participant OrderTrackingService
    participant OrderService
    participant ApplicationEventPublisher
    participant WebSocketListener

    CheckoutService->>OrderTrackingService: Schedule Order Status Updates

    User->>React: Open order tracking page
    React->>OrderTrackingWebSocketHandler: Connect (/ws/track)

    loop Until order is completed
        OrderTrackingService->>OrderService: Update Order Status
        OrderService->>ApplicationEventPublisher: Publish Order Status Changed Event
        ApplicationEventPublisher->>WebSocketListener: Deliver Event
        WebSocketListener->>OrderTrackingWebSocketHandler: Send Status Update
        OrderTrackingWebSocketHandler-->>React: Order Status Update
        React->>React: Update UI
    end
```