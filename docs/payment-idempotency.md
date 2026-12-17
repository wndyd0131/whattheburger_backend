### **2. 중복 Webhook 요청에 대비한 주문/환불 멱등성 & 재시도 안전성**

#### 2-1. 문제 정의

```mermaid
graph LR
  A[<strong>Stripe</strong] -->|재시도| B[<strong>Backend</strong>\nWebhook]
  B-->|실패| A
```

사용자의 결제 요청이 성공하면 Stripe는 백엔드의 Webhook으로 요청을 보내며, 백엔드는 요청을 받은 뒤 주문 생성 및 재고 차감 로직을 수행하게 됩니다.

그러나 백엔드에 문제가 발생해 실패 응답을 받거나 타임아웃이 발생하면 Stripe는 최대 3일간 이벤트 전달을 재시도합니다.

```mermaid
graph LR
  A[<strong>Backend</strong>\nWebhook] -->|중복 요청| B
  
  
  subgraph TX [트랜잭션]
      direction LR
	      B[주문 생성] --> C[재고 차감]
	      C -->|성공| 완료
	      C -->|실패| 환불
  end
```

따라서 *동일한 결제에 대해 Webhook이 여러 번 전달되거나 동시에 처리되더라도, 주문 생성 및 재고 차감이 중복되지 않아야 하며 환불 또한 중복 처리되지 않도록 해야 합니다.*

기존 구현에서는 UNIQUE 제약 조건에만 의존한 채로, 동일한 결제의 처리 상태와 관계 없이 주문 생성 및 재고 차감을 수행했습니다.

```java
@Transactional
public Order completePaidOrder(...) throws NonRetryableOrderProcessingException {
    CheckoutAttempt persistedAttempt = 
		    checkoutAttemptRepository
				    .findById(...)
            .orElseThrow(...);
    persistedAttempt.changePaymentStatus(PaymentStatus.PAID);
    checkoutAttemptRepository.save(persistedAttempt);

    Order order = buildOrderFromCheckoutAttempt(persistedAttempt);
    inventoryService.deductStock(order);
    return saveOrder(order);
}
```

이 구조에서는 다음과 같은 문제가 발생할 수 있었습니다.

![payment-idempotency-problem](docs/images/payment-idempotency/payment-idempotency-problem.png)

1. **중복 요청으로 인해 성공한 주문이 환불되는 문제**

   첫 번째 Webhook이 정상적으로 주문을 생성했더라도, 두 번째 Webhook이 동일한 재고를 다시 차감하려고 시도할 수 있습니다.

   이때 재고가 충분하다면 차감 후 주문 생성 루트를 타게 되지만, 기존에 주문 테이블에 적용한 `checkout_session_id` UNIQUE 제약 조건을 위반하게 되어 롤백이 되기 때문에 정상적으로 실패 처리 됩니다. 하지만 재고가 충분하지 않을 경우, 요청이 환불 루트를 타게 되어 성공된 주문에 대해서도 환불이 요청될 수 있습니다.

2. **동일 결제에 대한 중복 환불 요청**

   재고 부족으로 주문 생성이 실패한 경우에도 여러 Webhook이 각각 환불 API를 호출할 수 있어, 중복 환불의 위험이 있습니다.


#### 2-2. 원인 분석

**주문 처리 멱등성**

```mermaid
flowchart LR
    A[중복 Webhook] --> B[재고 차감 시도]
    B -->|재고 충분| C[주문 저장]
    C --> D[UNIQUE 위반으로 인한 롤백]
    B -->|재고 부족| E[정상 주문에 대한 오환불]

    style E fill:#FEE2E2,stroke:#DC2626,color:#DC2626
```

기존 구현에서는 `checkout_session_id`의 UNIQUE 제약 조건을 통해 중복 주문 저장을 방지하고 있었습니다. 그러나 해당 방식은 주문 저장 시점에 적용되는 것이기 때문에, 그 이전에 수행되는 재고 차감에 따른 중복 환불 처리를 방지할 수 없었습니다.

근본적인 원인은 동일 결제에 대한 이전 처리 결과를 확인하지 않고 주문 처리 로직을 반복 실행한다는 점이었습니다. 주문 처리 로직은 성공과 실패에 따라 후속 실행 로직이 “주문 완료”와 “환불”로 갈리기 때문에, 재시도를 할 때도 상태에 대한 정보가 필요합니다.

따라서 다음 두 가지 요구사항을 도출했습니다.

- **처리 상태 관리:** 이전 처리 결과를 영속적으로 기록하고, 현재 상태에 따라 주문 생성 또는 환불 처리 경로를 결정해야 합니다.
- **동시성 제어:** 동일 결제에 대한 동시 요청이 같은 처리 상태를 읽고 중복 실행하지 않도록 해야 합니다.

**환불 멱등성 및 재시도 안전성**

환불 또한 중복 요청이 발생할 수 있기 때문에 이를 방지할 필요가 있습니다.

```mermaid
flowchart LR
    subgraph A["DB 먼저 변경"]
        direction LR
        A1["DB 상태 변경\n(환불 실행)"] --> A2[장애 발생] -.-> A3[재시도 시 Stripe 환불 누락]
    end

    subgraph B["Stripe 먼저 호출"]
        direction LR
        B1[Stripe 환불 성공] --> B2[장애 발생] -.-> B3["DB 상태 미변경\n(환불 미실행)"]
        B3 --> B4[재시도 시 중복 환불 요청]
    end

    style A2 fill:#FEE2E2,stroke:#DC2626,color:#DC2626
    style B2 fill:#FEE2E2,stroke:#DC2626,color:#DC2626
```

다만, 특히 문제가 됐던 부분은 DB의 결제 상태 변경과 외부 Stripe 환불 API 호출을 하나의 트랜잭션으로 원자적으로 처리할 수 없다는 부분이었습니다.

환불 완료 상태를 먼저 DB에 커밋하면 장애 발생 시 실제 환불이 누락될 수 있고, 반대로 Stripe 환불을 먼저 실행하면 DB 상태 변경 전 장애로 인해 중복 환불 요청이 발생할 수 있습니다.

따라서 다음 두 가지 요구사항을 도출했습니다

- **환불 멱등성:** 동일 결제에 대해 환불을 여러 번 요청하더라도 실제 환불은 중복 실행되지 않아야 합니다.
- **재시도 안전성:** DB 상태 변경과 외부 환불 API 호출 사이에 장애가 발생하더라도, 재시도를 통해 환불이 누락되지 않고 최종적으로 DB와 Stripe의 상태가 일치해야 합니다.

#### 2-3. 개선 1 — CheckoutAttempt 상태 관리 및 비관적 락 사용

동일한 결제의 주문 처리를 직렬화하기 위해 `CheckoutAttempt`를 `PESSIMISTIC_WRITE` 락으로 조회하도록 변경했습니다.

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

트랜잭션 내부에서는 잠금을 획득한 후 현재 `PaymentStatus`를 확인하여 처리 경로를 결정합니다.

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

**동시성 제어 방식**

| 방식 | 처리 |
| --- | --- |
| 낙관적 락 | 충돌 감지 후 롤백 및 재시도 처리 |
| 비관적 락 | 상태 조회 시점부터 동일 결제에 대한 처리 직렬화 |

낙관적 락을 통해 상태 변경 시점에 버전 충돌을 감지하는 방식도 가능하지만, 충돌 발생 전까지 주문 생성 및 재고 차감 로직 또한 중복 실행될 수 있습니다.

따라서, 주문 처리의 중복 실행을 사전에 방지하고 상태별 처리 흐름을 단순화하기 위해서 비관적 락을 선택했습니다.

또한 `CheckoutAttempt`의 결제 상태에 따라 주문 처리 경로가 결정되므로, 상태 조회부터 주문 처리 및 상태 변경까지의 임계 영역을 보호하기 위해 해당 엔티티를 잠금 대상으로 설정했습니다.

**상태별 처리**

| PaymentStatus | 처리 |
| --- | --- |
| `PENDING` | 재고 차감 및 주문 생성 시도 |
| `PAID` | 이미 주문 처리가 완료되었으므로 종료 |
| `REFUND_PENDING` | 주문 생성을 건너뛰고 환불 처리 단계로 이동 |
| `REFUNDED` | 이미 환불 처리가 완료되었으므로 종료 |

`SELECT ... FOR UPDATE` 를 통해 같은 `CheckoutAttempt`에 대한 요청은 한 번에 하나씩 처리되며, 이후에 오게 될 요청은 앞선 트랜잭션이 커밋한 상태를 확인한 뒤 분기합니다.

이를 통해 동일 결제에 대해 주문 생성 로직이 반복 실행되는 것을 방지하도록 변경했습니다.

#### 2-4. 개선 2 — **환불 멱등성 및 재시도 안전성 확보**

**재고 부족 시 REFUND_PENDING 상태 커밋**

앞서 원인 분석에서 다룬 것처럼, 환불 루트를 실행할 경우 주문 처리와 Stripe 환불 API가 원자적으로 처리될 수 없어 재시도 과정에서 문제가 발생할 수 있습니다.

이를 위해서 주문 처리 트랜잭션 내에서 바로 `REFUNDED` 상태를 커밋하기보다, `REFUND_PENDING` 상태를 커밋하여 문제가 발생해도 다시 환불 경로로 수행되도록 설계했습니다.

해결 과정에서는 세부적으로 다음과 같은 문제를 해결해야 했습니다.

1. **`REFUND_PENDING` 이 롤백되는 문제**

   비관적 락과 상태 분기를 적용한 이후, 재고 부족 상황에서 `REFUND_PENDING` 이 롤백되는 문제도 고려해야 했습니다.

   기존에는 재고 부족 예외가 발생하면 `REFUND_PENDING`으로 변경한 뒤 예외를 다시 던지는 구조였습니다.

    ```java
    catch (NonRetryableOrderProcessingException e) {
        attempt.changePaymentStatus(PaymentStatus.REFUND_PENDING);
        checkoutAttemptRepository.save(attempt);
        throw e;
    }
    ```

   문제는 해당 예외가 트랜잭션의 롤백을 발생시키면서 상태 변경도 함께 롤백시킨다는 것이었습니다. 이렇게 되면 이후에 오게 될 Webhook이 다시 `PENDING` 상태를 읽고 주문 생성을 시도하며 환불 경로로 수렴하지 못하게 됩니다.

    ```java
    catch (NonRetryableOrderProcessingException e) {
        attempt.changePaymentStatus(PaymentStatus.REFUND_PENDING);
        checkoutAttemptRepository.save(attempt);
        return null;
    }
    ```

   재고 부족 시 예외를 던지는 대신 `null`을 반환함으로써 정상 처리하고, 환불이 필요한 상태를 DB에 커밋하도록 변경했습니다.

2. **내부 트랜잭션 경계 조정**

   **noRollbackFor 적용**

   기존 `inventoryService.deductStock()` 에는 `@Transactional` 이 적용되어 있었습니다. `@Transactional` 의 기본 `Propagation` 속성인 `REQUIRED` 에 의해 상위 트랜잭션에 영향을 주기 때문에, 내부 메서드에서 발생한 예외로 트랜잭션이 rollback-only 상태가 되면, 외부에서 예외를 처리하더라도 최종 커밋에 실패할 수 있습니다.

   따라서 재고 차감 메서드의 `InsufficientOptionStockException` 에 대해서는 트랜잭션을 rollback-only로 표시하지 않도록 롤백 정책을 변경했습니다.

    ```java
    @Transactional(
        noRollbackFor = InsufficientOptionStockException.class
    )
    public void deductStock(Order order) {
        // ...
    }
    ```

   **부분 커밋 방지**

   재고 부족 예외가 발생하더라도 트랜잭션을 롤백하지 않기 때문에, 일부 재고가 차감된 상태로 커밋되는 문제가 발생할 수 있습니다.

   이를 위해 `UPDATE` 이전에 모든 재고의 검증이 선행되도록 하고, 재고 수가 충족하는 경우에만 일괄 차감하도록 구현했습니다.

3. **주문 처리와 외부 환불 호출 분리**

   트랜잭션에서 재고 차감 실패 시 환불 대기 상태를 커밋하며 null을 반환합니다. 다만 null에는 다중의 의미가 부여될 수 있기 때문에, 따로 DB를 재조회하여 `CheckoutAttempt`의 상태가 환불 대기 상태로 변경됐음을 확인하도록 구현했습니다.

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

   이와 같이 환불이 필요한 상태를 DB에 먼저 커밋한 후 Stripe 환불 API를 호출하도록 처리 단계를 분리했습니다.

   이로써 환불 API 호출 전후 ( `REFUND_PENDING` 커밋 이후부터 `REFUNDED` 커밋 이전까지) 장애가 발생하더라도 환불 대기 상태가 유지되며, 이후 Webhook 요청에서 주문 생성 없이 환불을 재시도할 수 있도록 했습니다.

4. **Stripe 환불 API 멱등성 확보**

   마지막으로, 여전히 중복 요청이 환불 API를 호출할 수 있기 때문에 중복 환불이 발생할 수 있습니다.

   Stripe API에서 자체적으로 멱등성 키를 설정할 수 있기 때문에, 결제별 고정 Idempotency Key를 적용했습니다.

    ```java
    private Refund refundPayment(String paymentIntentId)
            throws StripeException {
    
        RequestOptions requestOptions =
            RequestOptions.builder()
                .setIdempotencyKey("refund:" + paymentIntentId)
                .build();
    
        RefundCreateParams params =
            RefundCreateParams.builder()
                .setPaymentIntent(paymentIntentId)
                .build();
    
        return Refund.create(params, requestOptions);
    }
    ```

   `PaymentIntentId`를 기반으로 고정된 키를 생성하므로 동일 결제에 대한 환불 재요청은 동일한 Idempotency Key를 사용합니다.

   Stripe가 해당 키를 보존하는 동안에는 같은 환불 요청의 중복 실행을 방지할 수 있습니다.

   이를 통해 DB에서는 주문 처리 상태와 환불 재시도 경로를 관리하고, 외부 Stripe API에서는 Idempotency Key를 활용하여 재시도 안전성을 확보하도록 설계했습니다.


#### 2-5. 검증 및 결과

**검증**

개선한 구조의 동작을 확인하기 위해 다음 항목을 검증했습니다.

![payment-idempotency-test](docs/images/payment-idempotency/payment-idempotency-test.png)

| 검증 시나리오 | 검증할 결과 | 결과 |
| --- | --- | --- |
| 동일 결제의 순차 Webhook 요청 | • 주문 1건 생성
• 재고 1회 차감 | Pass |
| 동일 결제의 동시 Webhook 요청 | • 주문 1건 생성 | Pass |
| 환불 요청 실패 | • 주문 0건 생성
• REFUND_PENDING 커밋
• 재고 불변 | Pass |
| 환불 요청 실패 후 재요청 성공 | • 첫 요청 시 주문 0건 생성
• 첫 요청 시 REFUND_PENDING 커밋
• 첫 요청 시 재고 불변
• 1차 재요청 시점에서 Refund.create 총 2번 호출됨
• 1차 재요청 성공 후 2차 재요청에서는 Refund.create를 호출하지 않음
• 첫 요청과 재요청에서 동일한 멱등성 키 사용
• 환불 성공 후 REFUNDED 상태 커밋 | Pass |
| 정상 주문에서 재고 소진 후 재요청 | • 환불 메서드 호출 0회 | Pass |
- Stripe 환불 API는 Mock으로 구성하여 환불 재시도 과정에서 동일한 멱등성 키 사용 여부와 결제 상태 변경을 검증했습니다.

**구현 결과**

- 같은 결제에 대한 순차 및 동시 Webhook 중복 요청에서 중복 주문 생성 및 정상 주문의 오환불 방지
- 환불 대기 상태 영속화를 통한 장애 발생 후 환불 재시도 경로 확보
- 결제별 고정 멱등성 키를 통한 환불 재요청의 멱등성 확보

**한계**

- 환불 복구가 Stripe Webhook 재전송에 의존
- Stripe의 멱등성 키 보존 기간에 의존