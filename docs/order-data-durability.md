# 1. 결제 확정 후 주문 데이터 유실 방지를 위한 영속화 설계

## 1-1. 문제 정의

![order-data-durability-before](docs/images/order-data-durability/architecture_before.PNG)
*변경 전 구조*

주문에서 PG사의 결제로 이어지는 요청 흐름에서, 기존에는 주문 데이터를 Redis에서만 관리하도록 설계했습니다. 사용자가 주문할 상품을 모두 결정한 뒤, 그 시점의 주문 스냅샷을 저장해야 했기 때문입니다. 스냅샷은 영구 보존하는 데이터가 아닐 뿐더러, 아직 준결정 상태이기 때문에 수정 가능성이 존재해 TTL을 지원하고 메모리 기반으로 I/O를 처리하는 Redis가 편의 및 성능 상 장점이 있다고 생각했습니다.

이후 사용자가 개인 및 주소 정보를 폼으로 입력한 뒤 결제 버튼을 누르게 되며, 백엔드에서는 CheckoutService에서 폼 정보 저장과 함께 Stripe 세션을 생성하게 됩니다. Stripe 세션 생성에 성공하면 사용자는 redirect url을 통해 결제를 시도하게 되며, 결제에 성공하면 백엔드 Webhook에서 요청을 받아 주문을 처리합니다.

하지만 해당 설계는 Webhook 처리 시점에 다음과 같은 문제를 발생시켜 데이터 정합성 측면에서의 약점이 있었습니다.

*“이미 외부 시스템을 통해 결제가 확정됐지만, Redis 데이터가 도중에 손실되어 **돈만 빠지고 주문은 없는** 복구 불가능한 상태가 되는 문제가 발생할 수 있습니다.”*

재시도에도 불구하고 다시 주문 생성 로직으로 이어지지 않을 경우, 비즈니스가 아닌 시스템 장애로 인한 환불로 이어지게 되며, 환불 과정에서 조차 장애가 발생하면 문제가 더욱 커지게 됩니다.

## 1-2. 원인 분석

주문 및 결제 요청 흐름의 데이터 의존성을 분석한 결과, 기존 구조에서는 Stripe를 통해 결제가 완료된 이후에도 주문 생성에 필요한 데이터가 Redis의 주문 세션에만 존재한다는 문제를 파악했습니다.

Stripe의 결제 처리와 내부 시스템의 주문 생성은 서로 다른 시점에 수행되기 때문에, 결제가 성공하더라도 Webhook을 처리하는 시점에 주문 세션을 조회할 수 있다는 보장이 없습니다.

**데이터 유실 및 복구 불가**

Redis의 기술적 특성을 검토하며, Redis에만 의존할 시 다음과 같은 문제가 발생할 수 있음을 파악했습니다.

| 위험 요소 | 문제 |
| --- | --- |
| TTL 만료 | Webhook 처리 전에 주문 세션의 TTL이 만료되면 주문 생성에 필요한 데이터가 삭제될 수 있음 |
| Eviction | 메모리 한도에 도달하고 키 제거 정책이 적용된 경우 주문 세션이 TTL 만료 전에 제거될 수 있음 |
| Redis 서버 장애 | 데이터가 유실되지 않더라도 Redis에 접근할 수 없는 동안 주문 생성이 불가능함 |

특히 일시적인 Redis 장애가 발생한 것이라면 재시도를 통해 복구할 수 있지만, 주문 세션 자체가 유실된 경우에는 재시도만으로는 주문을 복구할 수가 없습니다.

또한 Redis는 RDB와 AOF를 통한 영속화를 지원하지만, 영속화 방식 및 디스크 동기화 설정에 따라 장애 발생 시 일부 데이터가 유실될 수 있습니다.

| 복구 메커니즘 | 문제 |
| --- | --- |
| RDB 영속화 | 장애 발생 시 마지막 스냅샷 이후 변경된 데이터가 유실될 수 있음 |
| AOF 영속화 | `appendfsync everysec` 설정에서는 장애 시 최근 약 1초간의 변경 사항이 유실될 수 있음 |

**근본 원인**

결제 전과 처리 후 시점에서 각 주문 데이터의 성격이 다릅니다. 결제 전 주문 세션은 만료 및 유실을 허용할 수 있는 임시 데이터지만, 결제 시점부터는 주문 생성과 정합성을 위해 보존해야 하는 데이터가 됩니다.

따라서 다음과 같은 설계 요구사항을 도출하여 기존 구조 변경을 시도했습니다.

- 결제 전 임시 주문 세션의 자동 만료 기능은 유지해야 한다.
- 결제 시작 전에 주문 생성에 필요한 데이터를 영속적으로 보존해야 한다.
- 결제 완료 이후의 주문 생성 과정이 Redis의 가용성에 의존하지 않아야 한다.
- Webhook 처리 실패 시 보존된 데이터를 기반으로 주문 생성을 재시도할 수 있어야 한다.

## 1-3. 해결 방안 비교 및 선택

주문 데이터의 유실 가능성을 줄이고, 결제 완료 이후 주문 생성의 복구 가능성을 확보하기 위해 다음과 같은 해결 방안을 비교했습니다.

| 대안 | 장점 | 한계 |
| --- | --- | --- |
| Redis TTL 연장 | 구현이 단순함 | 서버 장애 및 Eviction 문제는 남음 |
| Redis 영속성 강화 | 데이터 유실 위험 감소 및 복구 가능성 향상 | 디스크 동기화 비용, TTL 및 Eviction 문제는 남음 |
| 모든 주문 세션을 MySQL에 저장 | 데이터 영속성 확보 | 임시 데이터까지 DB에서 관리해야 함 |
| 결제 시점에 MySQL에 영속화 | 임시 데이터와 중요 데이터의 저장 요구사항 분리 | 저장 구조 및 생명주기 관리 필요 |

**선택 및 근거**

Redis의 영속성을 강화하면 데이터 유실 위험을 줄일 수 있지만, 안정성 확보를 위해 추가적인 I/O 비용과 TTL 및 Eviction에 대한 별도 관리가 필요합니다.

또한 주문 생성 과정에서 이미 MySQL을 사용하고 있기 때문에, 결제 시 필요한 데이터를 MySQL에 영속화하는 것이 데이터 내구성 확보와 스토리지 의존성 감소 측면에서 적합하다고 판단했습니다.

따라서 결제 전까지는 Redis를 통해 임시 주문 세션을 관리하고, 결제 요청 시점에 주문 생성에 필요한 데이터를 MySQL에 영속화하는 방식을 선택했습니다.

## 1-4. 설계 변경 및 구현

결제 요청 시 주문 생성에 필요한 데이터를 영속화하기 위해 MySQL에 `CheckoutAttempt` 테이블을 추가했습니다.

| 데이터 | 역할 |
| --- | --- |
| 주문 스냅샷 | 결제 시점의 주문 내역 및 금액 정보 보존 |
| 사용자 입력 정보 | 주문 생성에 필요한 고객 및 배송 정보 보존 |
| 결제 처리 상태 | 주문 및 환불 처리 결과 관리 |

결제 요청 시 Redis 주문 세션 식별자를 Stripe 세션의 Metadata에 포함했던 기존 구조와는 달리, 변경 후에는 `CheckoutAttempt` 를 저장한 뒤 해당 식별자를 Metadata에 포함하도록 변경했습니다.

```java
CheckoutAttempt checkoutAttempt = orderService.createCheckoutAttempt(
        formRequestDto, orderSessionId, authentication, guestId);

Session checkoutSession = checkoutService.createCheckoutSession(
        checkoutAttempt, orderSessionId);
```

결제 성공 후 Webhook에서는 Metadata의 `checkoutAttemptId`를 기반으로 MySQL에 영속화된 주문 데이터를 조회하여 주문을 생성하도록 구현했습니다.


```java
.putMetadata(
    "checkoutAttemptId",
    checkoutAttempt.getCheckoutAttemptId().toString()
)
```

```java
CheckoutAttempt persistedAttempt = checkoutAttemptRepository
    .findByIdForUpdate(checkoutAttempt.getCheckoutAttemptId())
    .orElseThrow(...);

Order order = buildOrderFromCheckoutAttempt(persistedAttempt);
```

주문 스냅샷과 TTL은 여전히 필요하기 때문에 결제 전까지는 Redis에서 주문 세션을 관리하다가, 결제가 시도 되면 테이블에 데이터를 추가해 결제 단계에서 필요한 정보들을 DB에 영속화합니다.

![order-data-durability-test](docs/images/order-data-durability/architecture_after.PNG)
*변경 후 구조*

**관련 코드:**

- CheckoutController.java
- OrderService.java

**CheckoutAttempt 데이터**

| 구분 | 주요 필드 | 역할 |
| --- | --- | --- |
| 주문 스냅샷 | `order_record`, `total_price`, `tax_amount` | 결제 시점의 주문 내역 및 금액 정보 보존 |
| 사용자 입력 정보 | `first_name`, `email`, `phone_num`, `street_addr` 등 | 주문 생성에 필요한 고객 및 배송 정보 보존 |
| 결제 처리 상태 | `payment_status` | 결제 처리 상태 관리 |

**관련 코드:**

- CheckoutAttempt.java

## 1-5. 검증 및 결과

**검증**

통합 테스트로 다음 시나리오를 검증하며, Redis 장애로 인한 주문 생성 실패 방지 및 결제 시점에서 주문 생성 데이터 정합성 보장을 할 수 있었습니다.

![order-data-durability-test](docs/images/order-data-durability/order-data-durability-test.PNG)

| 검증 시나리오 | 검증 항목 | 결과 |
| --- | --- | --- |
| Redis 주문 세션 삭제 | 정상 주문 생성 | Pass |
| Redis 서버 종료 | 정상 주문 생성 | Pass |
| 첫 Webhook 처리 실패 | 재요청 시 정상 주문 생성 | Pass |
| 결제 전 주문 세션 누락 | 주문 세션이 없는 경우 Stripe 세션 생성 차단 | Pass |

관련 테스트 코드:

- StripeWebhookTest.java
- StripeWebhookWithRedisDownTest.java
- CheckoutFlowIntegrationTest.java

**결과**

결제 완료 후 주문 생성에 필요한 데이터를 MySQL에 영속화하여 Redis 장애 및 세션 유실 상황에서도 주문 생성을 재시도할 수 있는 구조를 확보했습니다.