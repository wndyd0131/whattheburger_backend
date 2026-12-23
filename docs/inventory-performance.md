### **3. 재고 차감 병목 분석 및 동시 요청 처리 성능 개선**

*주문-결제 흐름에서 공용 자원에 가장 자주 접근하게 되는 재고 차감 로직의 최대 안정 처리량을 측정하고, 병목 분석과 개선을 통해 처리 가능한 요청 유입량을 높이는 것을 목표로 했습니다.*

#### 3-1. 베이스라인 측정

향후 성능 개선을 위한 기준점을 확보하고자 부하 테스트를 진행했습니다.

1. 테스트 환경


    | 항목 | 설정 |
    | --- | --- |
    | 테스트 도구 | k6 |
    | 대상 | 재고 차감 API |
    | 테스트 서버 | AWS EC2 (t3.small) |
    | 부하 모델 | ramping-arrival-rate |
    | 요청 유입량 | 10 → 60 → 70 → 80 → 90 → 100 iter/s |
    | 부하 유지 시간 | 단계별 1분 증가 + 2분 유지 |
    | 최대 VU | 600 |
    | 총 테스트 시간 | 18분 |
    | 테스트 데이터 | 매장, 상품, 주문 라인 수 무작위 선택 (Seed 42 고정), 상품당 옵션은 기본값 사용  |
    | HikariCP 최대 크기 | 10 |
    - 참고
        - 요청 유입량을 단계적으로 증가시켜 각 부하 구간의 응답 시간과 처리 안정성을 확인하는 것이 목표이기 때문에, RPS를 점진적으로 늘려 실험하는 `ramping-arrival-rate` 방식을 사용했습니다.
        - 테스트 데이터는 매장, 상품, 주문 라인 수, 옵션 조합 변수가 있으며 모두 정해진 가중치가 있어 VU마다 확률적으로 선택하게 됩니다. 실험의 공정성을 최대화하기 위해서 고정 SEED로 입력값이 같도록 조정했습니다. 옵션 조합의 경우 해당 실험에서는 기본 조합만 사용했습니다.
2. 테스트 결과

   ![k6_baseline](images/inventory-performance/k6_baseline.png)

   **전체 테스트 집계**

   | 지표 | 수치 |
   | --- | --- |
   | p95 | 6,000ms |
   | p99 | 8,000ms |
   | dropped iteration | 696 |

   베이스라인 측정을 위해 `100 iter/s`까지 요청 유입량을 점진적으로 늘려 실험한 결과, 기존 로직은 `90 iter/s` 까지는 요청을 안정적으로 처리할 수 있는 것을 확인했습니다. 하지만 `100 iter/s` 구간에 진입하면서 응답 시간이 급격하게 상승하고 지연이 지속되는 현상을 확인했습니다.

   이에 해당 부하 구간에서 발생하는 성능 저하 원인을 분석하고, 안정적으로 처리할 수 있는 최대 요청 유입량을 높이기 위한 최적화를 진행했습니다.


#### 3-2. 병목 분석

k6에서 응답 지연이 발생한 시점에 HikariCP의 Pending Connections가 최대 189까지 증가하는 현상을 확인했습니다. 또한 Usage Time과 Acquire Time이 함께 증가했습니다.

![hikaricp_baseline](images/inventory-performance/hikaricp_baseline.png)

커넥션 점유 시간이 함께 증가한 것을 확인하여, 커넥션 점유 시간을 줄이는 것이 커넥션 풀의 대기 부담을 완화할 수 있는 개선 방향이라고 판단했습니다.

재고 차감 로직은 주문 데이터를 기반으로 필요한 재료와 수량을 계산하는 읽기 단계와, 계산된 수량만큼 매장 재고를 수정하는 쓰기 단계로 구성됩니다.

이에 반복적인 SQL 실행이 커넥션 점유 시간을 증가시키는 요인 중 하나일 수 있다는 가설을 세우고, 각 단계의 DB 접근 패턴을 분석했습니다.

#### 3-3. 개선 1 — N + 1 문제 해결

**변경 전**

```java
@Query("""
        SELECT DISTINCT po FROM ProductOption po
        JOIN FETCH po.option o
        WHERE po.id IN :ids
        """)
List<ProductOption> findAllWithOptionByIdIn(@Param("ids") Collection<Long> ids);
```

재고 차감 로직의 읽기 단계에서는 주문과 연관된 `ProductOption` 데이터를 모두 불러옵니다.

```java
for (StockRequirementLine line : lines) {
		ProductOption productOption = productOptionMap.get(line.productOptionId();
		for (OptionIngredient optionIngredient : productOption.getOption().getOptionIngredients()) {
				Long ingredientId = optionIngredient.getIngredient().getId();
		}
}
```

기존 Repository는 `ProductOption`과 `Option` 데이터만 Fetch Join 하고 있어, 재고 계산 과정에서 초기화되지 않은 `optionIngredients` 컬렉션에 접근할 때 추가 `SELECT`가 발생할 수 있었습니다.

실제 SQL 로그에서도 서로 다른 `option`에 대한 반복 조회가 발생하는 N+1 문제를 확인했습니다.

```sql
SELECT ...
FROM option_ingredient oi
LEFT JOIN ingredient i
    ON i.ingredient_id = oi.ingredient_id 
WHERE oi.option_id = ?
```

이러한 반복 쿼리는 재고 계산을 거치게 될 `option`이 많아질수록 커넥션 점유 시간이 길어지도록 할 수 있습니다. 하나의 커넥션이 `SELECT`쿼리를 N번 요청하게 되면, 그만큼 DB 또는 네트워크에 대한 통신 비용이 커져 커넥션 점유 시간을 증가시키고, 다른 요청의 커넥션 대기 시간에 영향을 끼치게 됩니다.

**변경 후**

```java
@Query("""
        SELECT DISTINCT po FROM ProductOption po
        JOIN FETCH po.option o
        JOIN FETCH o.optionIngredients 
        JOIN FETCH oi.ingredient i
        WHERE po.id IN :ids
        """)
List<ProductOption> findAllWithOptionByIdIn(@Param("ids") Collection<Long> ids);
```

`datasource-proxy` 라이브러리를 사용해 호출된 쿼리 수를 계산하는 `SqlCountFilter` 필터를 추가한 뒤 7개의 `option`을 갖는 주문 데이터 하나로 쿼리 수를 확인했습니다.

**변경 전**

```bash
Total=31 Select=24 Update=7 Insert=0 Delete=0
```

**변경 후**

```bash
Total=24 Select=17 Update=7 Insert=0 Delete=0
```

**Fetch Join 적용 전 vs. 적용 후 비교 결과**

*Fetch Join 적용 전*
![k6_fetch_join_before](images/inventory-performance/k6_fetch_join_before.png)

*Fetch Join 적용 후*
![k6_fetch_join_after](images/inventory-performance/k6_fetch_join_after.png)


| 지표 | Fetch Join 적용 전 | Fetch Join 적용 후 |
| --- | --- | --- |
| p95 | 6,000ms | 87ms |
| p99 | 8,000ms | 906ms |
| Dropped Iterations | 발생 | 없음 |

동일한 환경에서 테스트를 진행한 결과, Fetch Join 적용 후 방식이 p95 87ms, p99 906ms를 기록하며 기존 방식에 비해 응답 시간이 크게 개선된 것을 확인할 수 있었습니다. 또한, Dropped Iterations가 발생하지 않아 안정성 측면에서도 개선됨을 확인했습니다.

**HikariCP 지표**

*Fetch Join 적용 전*
![hikaricp_fetch_join_before](images/inventory-performance/hikaricp_fetch_join_before.png)

*Fetch Join 적용 후*
![hikaricp_fetch_join_after](images/inventory-performance/hikaricp_fetch_join_after.png)



| 지표 | Fetch Join 적용 전 | Fetch Join 적용 후 |
| --- | --- | --- |
| SELECT 실행 횟수 (스모크 테스트 기준) | 24 | 17 |
| Connection Usage Time | 40ms | 20ms |
| Connection Acquire Time | 100ms | 10ms |

Fetch Join 적용 이후 SELECT 실행 횟수가 스모크 테스트 기준 24회에서 17회로 감소했으며, Connection Usage Time과 Acquire Time도 각각 40ms에서 20ms, 100ms에서 10ms로 감소했습니다.

이를 통해 불필요한 반복 조회를 제거하는 것이 커넥션 점유 시간과 획득 대기 시간을 줄이는 데 효과가 있음을 확인했습니다.

#### 3-4. 개선 2 — 재고 차감 방식 비교

읽기 단계의 최적화를 통해 커넥션 점유 시간과 응답 시간을 개선했지만, 요청 유입량을 120 iter/s까지 증가시키자 Connection Usage Time과 Acquire Time이 다시 증가하는 현상을 확인했습니다.

이에 추가적인 성능 개선을 위해 쓰기 단계에서 실행되는 UPDATE 쿼리의 횟수와 DB 접근 패턴을 분석했습니다.

![hikaricp_deduct_120](images/inventory-performance/hikaricp_deduct_120.png)

**기존 구현**

기존에는 재료별로 조건부 원자적 업데이트를 반복하여 재고를 차감했습니다. 각 `UPDATE`는 재고 검증과 차감을 원자적으로 수행하며, 영향받은 행 수를 통해 해당 재료의 차감 성공 여부를 확인할 수 있습니다.

```java
for (Long ingredientId : ingredientIds) {
    int amount = deductionsByIngredient.get(ingredientId);
    int updated = storeInventoryRepository.deductStockAtomic(storeId, ingredientId, amount);

    if (updated == 0) {
		    // 재고 부족 확인 및 예외 처리
    }
}
```

**한계**

여러 재고를 단일 multi-row `UPDATE` 로 차감하면 SQL 실행 횟수를 줄일 수 있지만, 영향받은 행 수만으로는 어떤 재고가 부족했는지 식별하기 어렵습니다. 따라서 기존에는 재고별 UPDATE를 반복했으나, 이 방식은 재고 수에 비례하여 SQL 실행 및 DB 통신 비용이 증가한다는 한계가 있었습니다.

**개선 방향**

이에 재고 정합성과 부족 재고 식별 기능을 유지하면서 반복적인 DB 접근 비용을 줄이기 위해, <u>JDBC Batch</u>와 <u>비관적 락을 활용한 multi-row UPDATE</u> 방식을 검토했습니다.

1. JDBC Batch 적용

   기존 반복 쿼리의 문제 중 하나는 DB 통신이 재고 종류 수만큼 발생하기 때문에 DB 또는 네트워크 통신 비용이 증가한다는 것이었습니다. Batch를 사용하면 `MAX_BATCH_SIZE`만큼의 쿼리를 한 번에 묶을 수 있어 다수의 쿼리를 효율적으로 처리할 수 있습니다.

   **구현**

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

   **검증**

    1. `SQLCountFilter` 디버깅 결과

        ```bash
        Total=18 Select=17 Update=1 Insert=0 Delete=0
        ```

       `datasource-proxy`를 통해 JDBC 쿼리 집계를 확인한 결과, `UPDATE` 쿼리 호출 횟수가 기존 7회에서 1회로 줄어든 것을 확인할 수 있었습니다.

    **테스트**

    **환경 변경 사항**
    
    | 항목 | 설정 |
    | --- | --- |
    | 요청 유입량 | 10 → 50 → 100 → 120 iter/s |
    | 총 테스트 시간 | 12분 |
    
    **반복 Atomic Update vs. Batch Update 비교 결과**

	*반복 Atomic Update*
    ![k6_atomic_120](images/inventory-performance/k6_atomic_120.png)
    
    *Batch Update*
    ![k6_batch_120](images/inventory-performance/k6_batch_120.png)
    
    | 지표 | 반복 Atomic Update | Batch Update |
    | --- | --- | --- |
    | p95 | 3,000ms | 100ms |
    | p99 | 5,000ms | 280ms |
    | Dropped Iterations | 없음 | 없음 |
    
    Batch 적용 전과 적용 후 방식에 대해 `120 iter/s` 로 요청 유입을 올린 결과, 적용 후가 비교적 더 빠른 응답 시간과 높은 처리 안정성을 가져 개선됨을 확인할 수 있었습니다.
    
    **한계**
    
    JDBC Batch의 `UPDATE` 최적화
    
    앞선 `datasource-proxy`를 사용하는 `SQLCountFilter` 에서는 Batch가 하나의 실행으로 집계되었지만, 실제 MySQL 내부의 실행 횟수와는 구분할 필요가 있었습니다. 이에 마찬가지로 7개의 재고를 포함하는 요청 하나를 생성한 뒤, `performance_schema` 로 SQL 실행 기록을 확인했습니다. 
    
    ```sql
    SELECT
        THREAD_ID,
        EVENT_ID,
        EVENT_NAME,
        SQL_TEXT
    FROM performance_schema.events_statements_history_long
    WHERE SQL_TEXT LIKE 'UPDATE store_inventory%'
    ORDER BY THREAD_ID, EVENT_ID DESC;
    ```
    
    | 실행 계층 | 반복 Atomic Update | Batch Update |
    | --- | --- | --- |
    | JDBC Update 횟수 | 7회 | 1회 |
    | MySQL Update 횟수 | 7회 | 7회 |
    
    확인 결과, Batch를 통해서 DB 통신 효율은 개선했지만, `rewriteBatchedStatements=true`를 적용해도 여러 UPDATE 문이 하나의 multi-row `UPDATE`로 병합되지는 않아 MySQL에서는 여전히 재료별 `UPDATE` 를 실행했습니다.
    
    이에 DB 내부의 SQL 실행 횟수까지 줄이기 위해 단일 multi-row `UPDATE` 방식의 성능을 추가로 검토했습니다.

1. 비관적 락 적용

   비관적 락 방식은 `SELECT FOR UPDATE`문으로 미리 필요한 재고에 대한 락을 확보한 다음에 애플리케이션 로직을 통해 검증 및 차감을 할 수 있습니다. 재고 검증 전에 잠금을 획득하기 때문에 락 보유시간이 비교적 길어질 가능성이 있지만, 단일 multi-row `UPDATE`를 통해 SQL 실행 비용을 줄일 수 있다는 점에서 처리 성능이 개선될 것이라는 가설을 세우고 실험해 보았습니다.

   **구현**

   코드는 `SELECT FOR UPDATE` → 재고 수량 검증 → `CASE UPDATE` 순서로 실행됩니다.

    ```java
    // Lock
    List<StoreInventory> lockedInventories = storeInventoryRepository
           .findAllByStoreIdAndIngredientIdInForUpdate(storeId, ingredientIds);
    
    // Validate
    for (Long ingredientId : ingredientIds) {
        StoreInventory storeInventory = inventoryByIngredientId.get(ingredientId);
        // 재고 데이터가 없는 경우
        if (storeInventory == null) {
            throw new StoreInventoryNotFoundException(storeId, ingredientId);
        }
        // 재고가 부족한 경우
        int amount = deductionsByIngredient.get(ingredientId);
        if (storeInventory.getCurrentStock() < amount) {
            throw new InsufficientOptionStockException(
                    null,
                    ingredientId,
                    amount,
                    storeInventory.getCurrentStock()
            );
        }
    }
    
    // Update 
    int updated = storeInventoryJdbcRepository.deductByCase(
            storeId,
            ingredientIds,
            deductionsByIngredient
    );
    ```

   **비관적 락 코드**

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

   **CASE Update 코드**

    ```java
    String sql = """
                UPDATE store_inventory
                SET current_stock = current_stock - CASE ingredient_id
                %s
                ELSE 0
                END
                WHERE store_id = ?
                  AND ingredient_id IN (%s)
                """.formatted(caseClause.toString().trim(), inClause);
    
    return jdbcTemplate.update(sql, args.toArray());
    ```

   JPA의 `@Lock`을 통해`SELECT ... FOR UPDATE` 문을 요청하게 되어, 여러 재고 행에 락을 걸어줍니다. 이후, 모든 락을 보유한 상태에서 JDBC와 `CASE ... IN` 을 통해 재고 별로 분기를 생성하는 동적 쿼리를 사용해 하나의 `UPDATE`문으로 재고를 차감합니다.

   **검증**

   | 실행 계층 | Pessimistic Lock |
   | --- | --- |
   | JDBC Update 횟수 | 1회 |
   | MySQL Update 횟수 | 1회 |

   `datasource-proxy`와`performance_schema` 를 확인한 결과, DB 내에서도 실제로 `UPDATE` 쿼리가 딱 1번만 요청되는 것을 확인했습니다.

   **테스트**

   **환경 변경 사항**

   120 `iter/s` 를 안정적으로 처리하는 것을 확인한 뒤, 130 `iter/s` 로 요청 유입량을 올려 실험했습니다.

   | 항목 | 설정 |
   | --- | --- |
   | 요청 유입량 | 10 → 50 → 100 → 130 iter/s |
   | 총 테스트 시간 | 12분 |

   **Batch Update vs. Pessimistic 비교 결과**

   *Batch Update*
   ![k6_batch_130](images/inventory-performance/k6_batch_130.png)
   
   *Pessimistic Lock*
   ![k6_pessimistic_130](images/inventory-performance/k6_pessimistic_130.png)

   | 지표 | Batch Update | Pessimistic Lock |
   | --- | --- | --- |
   | p95 | 1,000ms | 340ms |
   | p99 | 3,000ms | 890ms |
   | Dropped Iterations | 없음 | 없음 |

   Batch Update와 비관적 락에 대해 `130 iter/s` 로 요청 유입을 올린 결과, 비관적 락이 비교적 더 빠른 응답 시간과 높은 처리 안정성을 갖는 것으로 확인할 수 있었습니다.


#### 3-5. 최종 결과 및 결론

동일한 130 iter/s 부하에서 두 방식을 비교한 결과, 비관적 락 방식은 JDBC Batch 대비 p95 응답 시간이 66%, p99 응답 시간이 70.3% 감소했습니다.

| 기준 | JDBC Batch | Pessimistic Lock |
| --- | --- | --- |
| p95 ≤ 1초 | 충족 | 충족 |
| p99 ≤ 2초 | 미충족 | 충족 |
| Dropped Iterations 미발생 | 충족 | 충족 |

두 방식 모두 Dropped Iterations 없이 처리했지만, JDBC Batch는 설정한 p99 2초 기준을 충족하지 못한 반면, 비관적 락 방식은 p95 340ms, p99 890ms를 기록하며 응답 시간 목표를 충족했습니다.

이에 재고 검증 후 단일 multi-row `UPDATE` 를 수행하는 비관적 락 방식을 최종적으로 선택했습니다.

다만, 선행 잠금으로 인한 락 보유 시간이 길어질 가능성이 있으므로, 동일 재고에 대한 경합이 심한 상황이나 재고 부족으로 인한 차감 실패가 빈번한 상황에서도 성능 및 처리 안정성을 추가로 검증할 필요가 있습니다.
