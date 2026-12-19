# 핵심 기능 및 구현

## 1. 매장 검색

매장 검색 기능을 도입하여 사용자의 위치 정보를 기준으로 매장을 검색하고, 매장까지의 이동 거리 및 시간 정보를 제공해야 합니다.

**1. 설계 및 구현**

```mermaid
flowchart LR
    A["<strong>사용자 위치</strong>"\n위도/경도] --> B[<strong>MySQL 공간 거리 계산</strong>\nST_Distance_Sphere]
    B --> C[<strong>Mapbox Matrix API</strong>\n도로 기반 이동 거리 및 시간]
    C --> D[<strong>매장 목록 반환</strong>\n매장 선택]
```

   사용자의 위치가 주어지면 MySQL의 ST_Distance_Sphere (지구 곡률)을 기반으로 사용자 위치와 매장 위치 간 공간 거리를 계산하여 특정 범위의 매장만 불러옵니다. 이후 필터링된 매장들에 대해 Mapbox Matrix API를 호출하여 실제 거리와 시간을 반환합니다.


**2. 선택 근거**

   전체 매장을 조회하여 경로를 계산할 경우 불필요한 DB 조회와 외부 API 호출이 발생할 수 있습니다.

   그래서 DB Spatial Query를 사용하여 후보 매장을 필터링하고 Mapbox Matrix API로 도로 이동 거리를 계산하는 2단계 매장 검색 구조를 설계했습니다.


---

**관련 코드**

- [StoreService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/StoreService.java) — 주변 매장 검색
- [StoreRepository.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/repository/StoreRepository.java) — 공간 거리 계산

## 2. 상품 카탈로그 및 커스터마이징

패스트푸드 주문 서비스에서는 상품마다 선택 가능한 옵션, 수량, 추가 가격 및 선택 제약이 다릅니다. 또한 프랜차이즈 특성상 본사의 공통 상품 정보를 재사용하면서도 매장별 상품 구성을 지원해야 합니다.

**1. 설계 및 구현**

   **상품 및 옵션 모델링**

   상품과 옵션을 분리하고 둘을 매핑하는 `ProductOption` 객체를 통해 상품별 허용 옵션, 기본 수량, 추가 옵션 등을 관리하도록 설계했습니다.

   또한 선택 규칙을 별도로 모델링하여 옵션 선택 가능 개수와 선택 방식에 대한 제약을 데이터 기반으로 관리하도록 구현했습니다.

   **프랜차이즈 상품 데이터 설계**

   공통 카탈로그를 유지하면서 매장별 상품 구성 변경을 지원하기 위해 세 가지 구조를 비교했습니다.

   | 방식 | 한계 |
       | --- | --- |
   | 단일 카탈로그 | 매장별 독립적인 구성 어려움 |
   | 매장별 테이블 복제 | 데이터 중복 및 동기화 부담 |
   | Catalog + Delta | 조회 및 병합 로직 복잡도 증가 |

   공통 상품 정보는 카탈로그에 저장하고, 매장별 추가 및 변경 사항을 별도로 관리하는 구조를 선택했습니다.

```mermaid
flowchart LR
    A["<strong>Catalog</strong>"\n공통 상품 정보] --- B[<strong>StoreProduct</strong>\n매장 A의 상품]
    A --- C[<strong>StoreProduct</strong>\n매장 B의 상품]
    B --- D[<strong>StoreOptionDelta</strong>\n변경 사항]
    C --- E[<strong>StoreOptionDelta</strong>\n변경 사항]
```

**2. 선택 근거**

   조회 시 데이터 병합 비용이 발생한다는 단점이 있지만, 전체 카탈로그의 중복 저장을 줄이면서 매장별 운영 정책을 반영할 수 있도록 설계했습니다.


---

**관련 자료**

- [도메인 설계 링크](https://github.com/wndyd0131/whattheburger_backend/blob/main/docs/domain_design.md)
- [StoreProductService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/StoreProductService.java) — 매장별 상품 비즈니스 로직

## 3. 장바구니 및 주문 세션

사용자가 상품과 옵션을 자유롭게 변경할 수 있는 장바구니와, 결제 전 검증된 주문 정보를 임시 보존하는 주문 세션을 분리하여 설계했습니다.

**1. 장바구니 관리**

   장바구니는 상품 추가, 삭제 및 옵션 변경이 빈번하게 발생하는 임시 데이터입니다. 해당 특성을 고려하여 인메모리 기반의 읽기/쓰기와 TTL을 통한 자동 만료를 지원하는 Redis를 저장소로 선택했습니다. 또한 장바구니의 데이터 저장 범위를 다음과 같이 분리했습니다.

   | 저장소 | 관리 데이터 |
       | --- | --- |
   | Redis | 상품 및 옵션 식별자, 수량, 사용자 선택 정보 |
   | MySQL | 상품 가격, 선택 규칙, 재고 등 원본 데이터 |

   장바구니 조회 및 검증 과정에서 MySQL의 상품 정보를 참조하여 선택한 옵션의 유효성과 재고를 검증하고 가격을 계산하도록 구현했습니다. DB 조회 비용이 발생하지만, 별도의 상품 캐시 동기화 없이 검증 시점의 상품 정보를 반영할 수 있습니다.

   **회원 및 비회원 장바구니**

   비회원에게는 UUID 기반의 식별자를 부여하여 장바구니를 관리하고, 로그인 시 비회원 장바구니를 회원 장바구니와 병합하도록 구현했습니다.

**2. 주문 세션 관리**

   장바구니는 사용자가 지속적으로 수정할 수 있는 데이터이므로, 결제 과정에서 장바구니를 직접 참조하기보다 주문하려는 상품 구성과 금액을 별도의 주문 세션에 스냅샷으로 저장하도록 설계했습니다.

   주문 세션은 결제 전까지 사용되는 임시 데이터이므로 TTL을 적용하여 일정 시간이 지나면 자동으로 만료시키고, 결제 요청 시에는 필요한 데이터를 MySQL의 `checkout_attempt` 테이블에 영속화하도록 구성했습니다.


---

**관련 코드**

- [CartService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/CartService.java) — 장바구니 비즈니스 로직
- [OrderService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/OrderService.java) — 주문 세션 비즈니스 로직

## 4. 주문 및 결제

Stripe를 활용하여 외부 결제 시스템을 연동하고, Webhook을 통해 결제 성공을 확인한 후 내부 주문을 생성하도록 설계했습니다.

**1. 주문 및 결제 처리**

   결제 요청과 주문 생성 시점을 분리하고, 각 단계의 데이터 특성에 따라 별도의 데이터 모델을 사용했습니다.

   | 데이터 모델 | 역할 |
       | --- | --- |
   | `OrderSession` | 결제 전 임시 주문 정보 관리 |
   | `CheckoutAttempt`  | 결제 시점의 주문 스냅샷, 사용자 입력 정보 및 결제 처리 상태 관리 |
   | `Order` | 결제 및 재고 차감이 정상적으로 처리된 주문 정보 관리 |

   사용자가 결제를 요청하면 주문 생성에 필요한 데이터를 `CheckoutAttempt`에 영속화한 뒤 Stripe 결제 세션을 생성합니다.

   Stripe Webhook을 통해 결제 성공을 확인한 후 `CheckoutAttempt`를 기반으로 재고 차감과 주문 생성을 수행하며, 재고가 부족하면 환불 처리 단계로 전환하도록 구현했습니다.

**2. 주문 데이터 모델링**

   상품 가격이나 옵션 구성이 변경되더라도 과거 주문 정보를 보존할 수 있도록 주문 당시의 상품명, 옵션 구성, 수량 및 가격을 스냅샷으로 저장했습니다.

**3. 주문 상태 관리 및 실시간 추적**

   결제 처리 상태와 주문 진행 상태는 서로 다른 생명 주기를 가지기 때문에, PaymentStatus와 OrderStatus를 분리하여 관리했습니다.

   결제가 완료된 이후에는 주문 확인, 준비, 배달, 완료 등의 주문 진행 상태를 관리하며, WebSocket을 통해 사용자에게 주문 상태 변경 정보를 실시간으로 전달하도록 구현했습니다.


---

**관련 코드**

- [CheckoutService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/CheckoutService.java) — 결제 비즈니스 로직
- [OrderService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/OrderService.java) — 주문 비즈니스 로직
- [OrderTrackingService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/OrderTrackingService.java) — 주문 추적 비즈니스 로직

#### 5. 재고 관리

패스트푸드 주문 시스템에서는 동일한 상품이라도 사용자가 선택한 옵션과 수량에 따라 실제 소모되는 재료와 수량이 달라집니다. 이러한 특성을 고려해 각 매장이 상품 단위가 아닌 재료 단위로 재고를 관리하도록 설계했습니다.

**1. 재고 데이터 모델링**

   사용자가 선택하는 옵션과 실제 소모되는 재료를 분리했습니다.

   | 데이터 모델 | 역할 |
       | --- | --- |
   | `Ingredient` | 공통 재료 |
   | `StoreInventory` | 매장별 재료 보유량 |
   | `OptionIngredient` | `COUNTABLE` (개수 단위) 옵션에 필요한 재료 및 소모량 |
   | `OptionQuantityIngredient` | `UNCOUNTABLE` (크기 또는 양 단위) 옵션에 필요한 재료 및 소모량 |

   옵션과 재료 간의 다대다 관계를 별도의 엔티티로 구성하여, 하나의 옵션이 여러 재료를 사용하거나 서로 다른 옵션이 동일한 재료를 사용하는 경우를 지원하도록 했습니다.

**2. 재고 계산**

옵션의 수량 유형에 따라 재고 소모량을 계산합니다.

| 수량 유형 | 계산 방식 |
| --- | --- |
| `COUNTABLE` | 패티, 치즈 등 선택 개수에 비례하여 소모량 계산 |
| `UNCOUNTABLE` | 음료 크기, 소스 양 등 선택된 수량 단계에 따라 정의된 소모량 계산 |
| `NONE` | 재고 차감 대상에서 제외 |

`InventoryRequirementCalculator`객체가 주문에 포함된 모든 상품의 옵션별 재료 소모량을 계산한 뒤, 동일한 재료에 대한 소모량을 합산하여 재료별 최종 차감 수량을 산출합니다.

**3. 재고 차감 시점**

재고 처리 시점에 대해 결제 전 재고 예약 방식과 결제 후 재고 차감 방식을 비교했습니다.

| 방식 | 장점 | 단점 |
| --- | --- | --- |
| 결제 전 재고 예약 | 결제 전 재고 확보 및 품절 위험 감소 | 미결제 재고 점유, 예약 만료 및 복구 로직 필요 |
| 결제 후 재고 차감 | 미결제 재고 점유 방지 및 재고 관리 복잡도 감소 | 결제 후 재고 부족에 따른 주문 취소 및 환불 가능성 |

패스트푸드 주문의 특성상 상품과 옵션 변경이 빈번하고, 하나의 상품이 여러 재료를 사용하기 때문에 재고 예약 방식에서는 재고 변경 및 복구 로직이 복잡해질 수 있다고 판단했습니다.

이에 결제 후 재고 차감 방식을 선택했습니다. 다만 한정 수량 상품처럼 품절 가능성이 높거나 특정 상품에 요청이 집중될 경우 결제 전 재고 예약 방식이 더 적합할 수 있다고 판단했습니다.

**4. 재고 정합성**

하나의 주문에는 여러 종류의 재료가 포함되며, 여러 사용자가 동일한 매장의 재고에 동시에 접근할 수 있습니다. 따라서 다음과 같은 정합성 요구사항을 정의했습니다.

- 동시 주문 상황에서도 재고 수량이 음수가 되지 않아야 합니다.
- 하나 이상의 재료가 부족한 경우 일부 재고만 차감되어서는 안 됩니다.
- 재고 차감과 주문 생성은 원자적으로 처리되어야 합니다.

이를 위해 차감 대상 재고 행을 잠근 뒤, 모든 재료의 재고 수량을 검증하고 일괄 차감하며, 재고 차감과 주문 생성을 동일한 트랜잭션에서 처리하도록 구현했습니다.

**정합성 검증**

JUnit 5 및 Testcontainers 기반 테스트를 통해 동시 재고 차감, 재고 부족, 주문 생성 실패 등의 상황에서 재고 정합성을 검증했습니다.

재고 정합성을 유지하면서 처리 성능을 개선하기 위한 동시성 제어 방식 비교 및 최적화 과정은 기술적 문제 해결 섹션에서 별도로 설명합니다.


---

**관련 코드**

- [InventoryService.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/service/InventoryService.java#L36-L85) — 재고 비즈니스 로직
- [InventoryRequirementCalculator.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/main/java/com/whattheburger/backend/domain/inventory/InventoryRequirementCalculator.java#L20-L68) — 재고 소모량 계산 클래스
- 테스트 코드 링크
    - [InventoryServiceConcurrencyTest.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/test/java/com/whattheburger/backend/integration/InventoryServiceConcurrencyTest.java#L123-L201)
    - [InventoryTransactionTest.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/test/java/com/whattheburger/backend/integration/InventoryTransactionTest.java#L98-L157)
    - [StripeWebhookTest.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/test/java/com/whattheburger/backend/integration/StripeWebhookTest.java#L293-L341)
    - [InventoryServiceTest.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/test/java/com/whattheburger/backend/service/InventoryServiceTest.java#L143-L166)
    - [InventoryRequirementCalculatorTest.java](https://github.com/wndyd0131/whattheburger_backend/blob/main/src/test/java/com/whattheburger/backend/domain/inventory/InventoryRequirementCalculatorTest.java#L42-L101)