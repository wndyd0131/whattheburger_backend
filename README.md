# Whattheburger (Fast Food Order System)

<!-- <p align="center">
  <b><a href="#korean">🇰🇷 한국어 (KOR)</a></b> | <b><a href="#english">🇺🇸 English (ENG)</a></b>
</p> -->

## 목차
- [프로젝트 소개](#1-프로젝트-소개)
- [핵심 설계](#2-핵심-설계-의사결정)
- [상세 문서](#3-상세-문서)

# 1. 프로젝트 개요

## Whattheburger [패스트푸드 주문 시스템]
### 소개
패스트푸드 주문 서비스를 모델링한 개인 풀스택 프로젝트입니다. 매장 선택부터 실시간 주문 추적까지 전체 주문 프로세스에 대하여 설계/구현/테스트/배포 전 과정을 마쳤습니다.
구현 이후에는 배포 환경에서 발생할 수 있는 주문-결제 흐름의 데이터 정합성 및 장애 문제와 성능 병목을 분석하고, 실험과 테스트를 통해 시스템의 안정성과 처리 성능을 개선했습니다.
### 개발 기간
  - 2025.03 - 2026.10
### 개발 인원
  - 1인
### 프론트엔드 저장소
  - [https://github.com/wndyd0131/whattheburger_frontend](https://github.com/wndyd0131/whattheburger_frontend)

### 주요 기능

- 프랜차이즈 매장 검색 및 선택
- 상품 커스터마이징 (옵션, 수량 등)
- Redis 기반 장바구니
- 주문 스냅샷 생성
- Stripe 결제
- Webhook 기반 주문 생성
- WebSocket 기반 실시간 주문 상태 조회
- 주문 내역 조회

### **기술 스택**

#### **백엔드**

- Spring Boot
- Spring Security
- JPA / Hibernate
- Redis
- MySQL
- AWS S3

#### **프론트엔드**

- React

#### **인프라**

- AWS EC2
- Nginx
- Docker
- Github Actions

#### **외부 서비스**

- Stripe
- Mapbox

#### **테스트**

- JUnit5
- Testcontainers

#### **성능 측정 및 모니터링**

- k6
- Prometheus
- Grafana

#### **기타**

- WebSocket
- Python

### 스크린샷

![image.png](docs/image.png)

![image.png](docs/image%201.png)

---
# 2. 핵심 기능
회원 가입 / 매장 선택 / 메뉴 커스터마이징 / 장바구니 / 주문 / 결제 / 실시간 주문 추적

# 3. 시스템 아키텍처
## 3-1. 인프라 아키텍처
![System Architecture](docs/Infra&Deployment_Architecture.drawio.png)
## 3-2. 시스템 아키텍처
```mermaid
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
            CART[Cart]
            ORDER[Order]
            ORDER_SESSION[Order Session]
            CHECKOUT[Checkout]
            CHECKOUT_ATTEMPT[Checkout Attempt]
            INVENTORY[Inventory]
            PRODUCT[Product]
            STORE[Store]
            USER_MOD[User]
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
    NGINX --> WS

    API --> AUTH
    API --> CART
    API --> ORDER
    API --> PRODUCT
    API --> STORE
    API --> USER_MOD
    API --> ORDER_SESSION
    API --> CHECKOUT

    WS --> ORDER

    AUTH --> MYSQL
    USER_MOD --> MYSQL
    PRODUCT --> MYSQL
    STORE --> MYSQL
    INVENTORY --> MYSQL
    ORDER --> MYSQL
    ORDER --> INVENTORY --> MYSQL
    CHECKOUT --> CHECKOUT_ATTEMPT --> MYSQL
		
    CART --> REDIS
    ORDER_SESSION --> REDIS

    PRODUCT --> S3
    STORE -->|거리/배달| MAPBOX

    CHECKOUT --> STRIPE
    STRIPE -->|Webhook| NGINX
```
## 3-3. 서비스 저장소
```mermaid
flowchart TB
    APP[Spring Boot]

    MYSQL[(MySQL<br/>회원 / 매장 / 상품 / 주문 / 재고 / 결제)]
    REDIS[(Redis<br/>장바구니 / 주문 세션)]
    S3[(S3<br/>상품 이미지)]

    APP --> MYSQL
    APP --> REDIS
    APP --> S3
```
## 3-4. 주요 요청 흐름
### a. 주문 생성 및 결제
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
### b. 재고 차감
```mermaid
sequenceDiagram
    participant Stripe
    participant API as Spring Boot
    participant DB as MySQL

    Stripe->>API: checkout.session.completed
    API->>DB: CheckoutAttempt FOR UPDATE

    alt 이미 PAID / REFUNDED / REFUND_PENDING
        API-->>Stripe: 200 OK
    else 처리 진행
		    API->>DB: CheckoutAttempt → PAID
        API->>API: Order 빌드 (PAID)
        Note over API,DB: deductStock(Order)
        API->>DB: ProductOption / POOQ 조회
        API->>API: 재료별 필요량 집계 (정렬)
        API->>DB: store_inventory PESSIMISTIC_WRITE (일괄 잠금)
        API->>API: 전 재료 재고 검증
        
        alt 재고 충분
            API->>DB: UPDATE store_inventory … CASE (일괄 차감)
            API->>DB: INSERT Order
            API-->>Stripe: 200 OK
        else 재고 부족
            API->>DB: CheckoutAttempt → REFUND_PENDING
            API-->>Stripe: 200 OK (트랜잭션 커밋 후)
            API->>DB: CheckoutAttempt 재조회
            API->>Stripe: Refund
            API->>DB: CheckoutAttempt → REFUNDED
        end
        API-->>Stripe: 200 OK
    end
```

# 4. 핵심 문제 해결
## 1. 결제 확정 후 주문 데이터 유실 방지를 위한 영속화 설계
### **문제**
이미 외부 시스템을 통해 결제가 확정됐지만, Redis에 저장한 임시 세션 데이터가 도중에 손실되어 “돈만 빠지고 주문은 없는”, 기존 흐름으로는 주문을 복구할 수 없는 상태가 되는 문제를 발견했습니다.
### **해결**
결제 완료 후 주문 생성 과정에서 Redis 의존성을 제거하기 위해 MySQL에 CheckoutAttempt 테이블을 추가했습니다.

결제 요청 전까지는 Redis에서 주문 세션을 관리하고, 결제 요청 시에는 주문 스냅샷과 사용자 입력 정보를 MySQL에 영속화합니다.
#### CheckoutAttempt 생성
```java
CheckoutAttempt checkoutAttempt = orderService.createCheckoutAttempt(
        formRequestDto, orderSessionId, authentication, guestId);

Session checkoutSession = checkoutService.createCheckoutSession(
        checkoutAttempt, orderSessionId);
```
관련 코드:
- [CheckoutController.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/controller/CheckoutController.java)
- [OrderService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/OrderService.java)
#### CheckoutAttempt 데이터
| 구분 | 주요 필드 | 역할 |
| --- | --- | --- |
| 주문 스냅샷 | `order_record`, `total_price`, `tax_amount` | 결제 시점의 주문 내역 및 금액 정보 보존 |
| 사용자 입력 정보 | `first_name`, `email`, `phone_num`, `street_addr` 등 | 주문 생성에 필요한 고객 및 배송 정보 보존 |
| 결제 처리 상태 | `payment_status` | 결제 처리 상태 관리 |
| 식별자 | `checkout_attempt_id`, `checkout_session_id` | 결제 시도, Stripe 세션 |
관련 코드:
- [CheckoutAttempt.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/domain/checkout/CheckoutAttempt.java)

#### 결제 후 주문 생성
Stripe Session 생성 시 checkoutAttemptId를 Metadata에 포함합니다.
```java
.putMetadata(
    "checkoutAttemptId",
    checkoutAttempt.getCheckoutAttemptId().toString()
)
```
Webhook에서 해당 식별자를 기반으로 CheckoutAttempt를 조회하고, 영속화된 주문 스냅샷을 사용하여 주문을 생성합니다.
```java
CheckoutAttempt persistedAttempt = checkoutAttemptRepository
    .findByIdForUpdate(checkoutAttempt.getCheckoutAttemptId())
    .orElseThrow(...);

Order order = buildOrderFromCheckoutAttempt(persistedAttempt);
```
- [CheckoutService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/CheckoutService.java)
- [OrderService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/OrderService.java)

### 검증 및 결과
#### 검증 시나리오
| 검증 시나리오   | 기대 결과 | 결과 |
|-----------|---|--|
| Redis 주문 세션 삭제 | 정상 주문 생성 | Pass |
| Redis 서버 종료 | 정상 주문 생성 | Pass |
| 첫 Webhook 처리 실패  | 	재요청 시 주문 생성 | Pass |
| 결제 전 주문 세션 누락 | Stripe 세션 생성 차단 | Pass |

관련 테스트 코드:
- [StripeWebhookTest.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/test/java/com/whattheburger/backend/integration/StripeWebhookTest.java)
- [StripeWebhookWithRedisDownTest.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/test/java/com/whattheburger/backend/integration/StripeWebhookWithRedisDownTest.java)
- [CheckoutFlowIntegrationTest.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/test/java/com/whattheburger/backend/integration/CheckoutFlowIntegrationTest.java)

#### 결과
결제 완료 후 주문 생성에 필요한 데이터를 MySQL에 영속화하여 Redis 장애 및 세션 유실 상황에서도 주문 생성을 재시도할 수 있는 구조를 확보했습니다.

---

## 2. 주문 및 환불 멱등성 & 재시도 안전성

### 문제
Stripe Webhook은 실패 또는 타임아웃 시 동일 이벤트를 재전송합니다.

기존 구조에서 동일 결제의 처리 상태를 확인하지 않고 로직 수행이 반복되어, 다음 문제가 발생할 수 있는 위험을 발견했습니다.
- 중복 주문/재고 차감
- 정상 주문의 오환불
- 중복 환불

### 해결
**결제 상태 기반의 멱등성 처리**

결제 처리 상태를 DB에 영속화하고, 비관적 락을 통한 동시성 제어와 상태 기반 처리 분기를 적용하여 주문 및 환불의 멱등성을 확보했습니다. 또한 외부 환불 API의 호출을 DB 트랜잭션과 분리하고, 재시도 가능한 환불 처리 구조를 설계했습니다.

1. **비관적 락과 상태 분기**

    비관적 락을 이용해 Webhook A와 B의 CheckoutAttempt 데이터 접근을 직렬화했고, PENDING / PAID / REFUNDED / REFUND_PENDING 상태를 통해 중복 주문/환불을 방지했습니다.

    ```java
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT ca FROM CheckoutAttempt ca
        WHERE ca.checkoutAttemptId = :id
        """)
    Optional<CheckoutAttempt> findByIdForUpdate(
        @Param("id") UUID id
    );
    ```
    ```java
    @Transactional
    public Order completePaidOrderWithLock(...) {
    CheckoutAttempt attempt =
    checkoutAttemptRepository.findByIdForUpdate(...)
    .orElseThrow();
    
        if (attempt.getPaymentStatus() == PaymentStatus.PAID
                || attempt.getPaymentStatus() == PaymentStatus.REFUNDED
                || attempt.getPaymentStatus() == PaymentStatus.REFUND_PENDING) {
            return null;
        }
    
        try {
            return doCompletePaidOrder(...);
        } catch (NonRetryableOrderProcessingException e) {
            attempt.changePaymentStatus(PaymentStatus.REFUND_PENDING);
            checkoutAttemptRepository.save(attempt);
            return null;
        }
    }
    ```
   관련 코드:
    - [CheckoutAttemptRepository.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/repository/CheckoutAttemptRepository.java)
    - [OrderService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/OrderService.java)


2. **환불 대기 상태 영속화**

   외부 환불 API의 실패 가능성을 고려하여, 재고 부족 시 REFUND_PENDING 상태를 커밋하고 이후 재요청에서 환불 처리를 재개할 수 있도록 설계했습니다.

   ```java
   catch (NonRetryableOrderProcessingException e) {
        attempt.changePaymentStatus(PaymentStatus.REFUND_PENDING);
        checkoutAttemptRepository.save(attempt);
        return null;
   }
   ```

3. **외부 API 호출 분리**

    DB 트랜잭션 롤백으로 외부 환불을 취소할 수 없다는 점을 고려하여, 환불 API 호출을 트랜잭션 밖으로 분리했습니다.

    ```java
    Order order =
        orderService.completePaidOrderWithLock(...);

    CheckoutAttempt refreshed =
        checkoutAttemptRepository.findById(...).orElseThrow();
    
    if (refreshed.getPaymentStatus() == PaymentStatus.REFUND_PENDING) {
        refundPayment(pi.getId());
        orderService.markCheckoutAttemptRefunded(
            refreshed.getCheckoutAttemptId()
        );
        return;
    }
   ```

4. **Idempotency Key 적용**

   환불 재시도 시 중복 환불을 방지하기 위해 동일 결제에 대해 고정된 멱등성 키를 적용했습니다.
    ```java
   private Refund refundPayment(String paymentIntentId) {

        RequestOptions requestOptions =
            RequestOptions.builder()
                .setIdempotencyKey("refund:" + paymentIntentId)
                .build();
    
        return Refund.create(params, requestOptions);
    }
   ```

### 검증 및 결과
#### 검증 시나리오
| 검증 시나리오              | 기대 결과 | 결과   |
|----------------------|-------|------|
| 동일 결제의 순차 Webhook 요청 | - 주문 1건 생성 <br/>- 재고 1회 차감 | Pass |
| 동일 결제의 동시 Webhook 요청 | - 주문 1건 생성 | Pass |
| 환불 요청 실패             | - 주문 0건 생성<br/> - REFUND_PENDING 커밋<br/> - 재고 불변 | Pass |
| 환불 요청 실패 후 재요청 성공    | - 첫 요청 시 주문 0건 생성<br/> - 첫 요청 시 REFUNDED 커밋<br/> - 첫 요청 시 재고 불변<br/> - 재요청 시점에서 Refund.create 2번 호출<br/> - 성공 후 2차 재요청 시점에서 Refund.create 0회 호출 | Pass |
| 정상 주문에서 재고 소진 후 재요청  | - 환불 메서드 호출 0회 | Pass |

관련 테스트 코드:
- [StripeWebhookTest.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/test/java/com/whattheburger/backend/integration/StripeWebhookTest.java)

---

## 3. 재고 차감 병목 분석 및 동시 요청 처리 성능 개선

### 문제
재고 차감 로직의 병목을 분석하고, DB 접근 패턴을 최적화하여 안정적으로 처리할 수 있는 요청 유입량을 높였습니다.

#### 문제 정의 및 베이스라인 측정
재고 차감 API에 대해 요청 유입량을 단계적으로 증가시키며 처리 성능을 측정했습니다.

| 항목 | 설정                                                    |
|----|-------------------------------------------------------|
| 테스트 도구 | k6                                                    |
| 대상 | 재고 차감 API                                             |
| 테스트 서버 | AWS EC2 (t3.small)                                    |
| 부하 모델 | ramping-arrival-rate                                  |
| 요청 유입량 | 10 → 60 → 70 → 80 → 90 → 100 iter/s                   |
| 단계별 부하 | 단계별 1분 증가 + 2분 유지                                     |
| 최대 VU | 600                                                   |
| 총 테스트 시간 | 18분                                                   |
| HikariCP 최대 크기 | 10                                                    |
| 테스트 데이터 | - 매장, 상품, 주문 라인 수 무작위 선택 (Seed 42 고정)<br/> - 기본 옵션 조합 |

#### 측정 결과
| 지표 | 베이스라인 |
|----|-------|
| p95 | 6,000ms |
| p99 | 8,000ms |
| Dropped Iterations | 696   |

90 iter/s까지는 안정적인 처리가 가능했으나, 100 iter/s 구간에서 응답 시간이 급격하게 증가하고 미실행 iteration이 발생했습니다.

### 병목 분석
응답 지연이 발생한 시점에 HikariCP의 Pending Connections가 최대 189까지 증가했습니다. 또한 Connection Usage Time과 Acquire Time이 함께 증가하는 현상을 확인했습니다.

![hikaricp_baseline](docs/hikaricp_baseline.png)

이에 커넥션 점유 시간이 증가하는 원인을 파악하기 위해 재고 차감 로직을 읽기 단계와 쓰기 단계로 구분하여 분석했습니다.

### 개선 1 — Fetch Join을 통한 조회 최적화
#### 문제
기존 `Repository`에서는 `ProductOption`과 `Option`만 Fetch Join하고 있어, 재고 계산 과정에서 `optionIngredients` 컬렉션에 접근할 때 추가 `SELECT`가 발생하는 N+1 문제를 확인했습니다.

#### 해결
재고 계산에 필요한 연관 엔티티를 Fetch Join 대상에 포함하여 반복적인 `SELECT` 실행을 제거했습니다.
```java
@Query("""
    SELECT DISTINCT po FROM ProductOption po
    JOIN FETCH po.option o
    JOIN FETCH o.optionIngredients oi
    JOIN FETCH oi.ingredient i
    WHERE po.id IN :ids
    """)
List<ProductOption> findAllWithOptionByIdIn(
    @Param("ids") Collection<Long> ids
);
```
관련 코드
- [ProductOptionRepository.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/repository/ProductOptionRepository.java)
- [ProductOptionOptionQuantityRepository.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/repository/ProductOptionOptionQuantityRepository.java)

#### 검증 및 결과
datasource-proxy를 활용하여 동일 주문 데이터에 대한 SQL 실행 횟수를 측정하고, 기존과 동일한 부하 조건으로 성능을 비교했습니다.

**Datasource Proxy 로그**
```bash
# 재고 7개 포함 상품 요청에 대한 결과
Total=31 Select=24 Update=7 Insert=0 Delete=0 # 변경 전
Total=24 Select=17 Update=7 Insert=0 Delete=0 # 변경 후
```

**지표**

| 지표                            | 적용 전    | 적용 후  |
|-------------------------------|---------|-------|
| SELECT 실행 횟수 (단일 요청)          | 24      | 17    |
| p95                           | 6,000ms | 87ms  |
| p99                           | 8,000ms | 906ms |
| Dropped Iterations            | 696     | 0     |
| Connection Usage Time (max)   | 40ms    | 20ms  |
| Connection Acquire Time (max) | 100ms   | 10ms  |

**HikariCP 그래프**

![hikaricp_fetch_join](docs/hikaricp_fetch_join.png)

**결과**

불필요한 조회를 제거하여 커넥션 점유 및 획득 대기 부담을 줄였으며, 동일 부하에서 미실행 iteration 없이 요청을 처리했습니다.

### 개선 2 — 재고 차감 방식 비교 및 최적화
#### 문제
조회 최적화 이후에도 더 높은 부하에서 성능 저하가 발생했습니다.

기존 재고 차감 방식은 재료별 조건부 원자적 UPDATE를 반복적으로 수행하기 때문에, 재료 수에 비례하여 SQL 실행 및 DB 통신 비용이 증가하는 한계가 있었습니다.

#### 해결
따라서 다음 차감 방식들을 비교 분석하여 최적화를 수행했습니다.

| 방식 | 장점    | 단점 |
|----|-------|--|
| 반복 Atomic Update | 검증과 차감의 원자성 확보 | 반복적인 DB 접근 |
| JDBC Batch | JDBC 호출 및 통신 비용 감소 | MySQL 내부 반복 UPDATE |
| 비관적 락 + CASE UPDATE | 단일 multi-row UPDATE 가능 | 선행 잠금에 따른 락 보유 시간 증가 가능성 |

**대안1. JDBC Batch**

여러 UPDATE를 JDBC Batch로 묶어 DB 통신 비용을 줄이는 방식입니다.

```java
public int[] deductStockAtomicBatch(Long storeId, List<Long> ingredientIds, Map<Long, Integer> amounts) {
    int[][] chunks = jdbcTemplate.batchUpdate(
            DEDUCT_STOCK_ATOMIC_SQL,
            ingredientIds,
            MAX_BATCH_SIZE,
            (ps, ingredientId) -> {
                int amount = amounts.get(ingredientId);
                ps.setInt(1, amount);
                ps.setLong(2, storeId);
                ps.setLong(3, ingredientId);
                ps.setInt(4, amount);
            }
    );
    return Arrays.stream(chunks).flatMapToInt(Arrays::stream).toArray();
}
```

기존 반복 업데이트와는 달리 DB 왕복이 1번 발생하여 I/O 시간을 줄일 수 있습니다.

```bash
# Datasource Proxy 결과
Total=18 Select=17 Update=1 Insert=0 Delete=0 # Update 1회
```

다만, datasource-proxy와 MySQL의 performance_schema를 비교한 결과, JDBC 호출 횟수는 감소했지만 MySQL 내부의 UPDATE 실행 횟수는 동일했습니다.
```sql
-- 여전히 Update 7회
SELECT
    THREAD_ID,
    EVENT_ID,
    EVENT_NAME,
    SQL_TEXT
FROM performance_schema.events_statements_history_long
WHERE SQL_TEXT LIKE 'UPDATE store_inventory%'
ORDER BY THREAD_ID, EVENT_ID DESC;
```

관련 코드
- [InventoryService.java](https://github.com/wndyd0131/whattheburger_backend/blob/perf/stock-deduction-atomic-update-v2/src/main/java/com/whattheburger/backend/service/InventoryService.java)
- [StoreInventoryBatchRepository.java](https://github.com/wndyd0131/whattheburger_backend/blob/perf/stock-deduction-atomic-update-v2/src/main/java/com/whattheburger/backend/repository/StoreInventoryBatchRepository.java)

**대안 2. 비관적 락 + CASE UPDATE**

필요한 재고 행을 먼저 잠근 뒤, 모든 재고의 수량을 검증하고 단일 UPDATE로 차감하는 방식입니다.

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@Query("""
            SELECT si FROM StoreInventory si
            WHERE si.store.id = :storeId
              AND si.ingredient.id IN :ingredientIds
            """)
List<StoreInventory> findAllByStoreIdAndIngredientIdInForUpdate(
        @Param("storeId") Long storeId,
        @Param("ingredientIds") Collection<Long> ingredientIds
);
```

관련 코드:
- [InventoryService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/InventoryService.java)
- [StoreInventoryJdbcRepository.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/repository/StoreInventoryJdbcRepository.java)

CASE UPDATE를 통해 동적 쿼리를 실행하여 수량에 따라 재고를 차감합니다.
```sql
UPDATE store_inventory
SET current_stock = current_stock - CASE ingredient_id
    WHEN ? THEN ?
    WHEN ? THEN ?
    ELSE 0
END
WHERE store_id = ?
  AND ingredient_id IN (?, ?)
```

**차감 방식별 Update 횟수**

| 지표 | 반복 Atomic | Batch | Lock + CASE |
|--|--|--|--|
| JDBC Update | 7 | 1 | 1 |
| MySQL Update | 7 | 7 | 1 |

**130 iter/s 부하 테스트 결과 (전체 범위 기준)**

| 지표                            | Batch   | Lock + CASE |
|-------------------------------|---------|-------------|
| p95                           | 1,000ms | 340ms       |
| p99                           | 3,000ms | 890ms       |
| Dropped Iterations            | 0       | 0           |
| Connection Pending (max)      | 189     | 15          |
| Connection Usage Time (max)   | 33ms    | 30ms        |
| Connection Acquire Time (max) | 110ms   | 38ms         |

**JDBC Batch HikariCP 지표**

![hikaricp_jdbc_batch](docs/hikaricp_jdbc_batch.PNG)

**비관적 락 HikariCP 지표**

![hikaricp_pessimistic_lock](docs/hikaricp_pessimistic_lock.PNG)

**결과**

| 성능 목표                  | Batch | Lock + CASE |
|------------------------|-------|-------------|
| p95 ≤ 1초               | 충족    | 충족          |
| p99 ≤ 2초               | 미충족   | 충족          |
| Dropped Iterations = 0 | 충족    | 충족          |

비관적 락과 CASE UPDATE를 적용한 방식이 동일한 부하 조건에서 설정한 응답 시간 목표를 모두 충족했으므로 최종 구현으로 선택했습니다.

**최종 개선 성과**
- 안정적으로 처리한 요청 유입량: 90 → 130 iter/s
- `SELECT`, `UPDATE` 실행 횟수 감소
- 동일 최대 130 iter/s 부하에서 JDBC Batch 대비 p95 응답 시간 66% 감소

관련 테스트 코드
- [InventoryServiceConcurrencyTest.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/test/java/com/whattheburger/backend/integration/InventoryServiceConcurrencyTest.java)
- [InventoryTransactionTest.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/test/java/com/whattheburger/backend/integration/InventoryTransactionTest.java)