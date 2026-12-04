package com.whattheburger.backend.integration;

import com.stripe.model.Event;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.RefundCreateParams;
import com.whattheburger.backend.domain.User;
import com.whattheburger.backend.service.CheckoutService;
import com.whattheburger.backend.domain.checkout.CheckoutAttempt;
import com.whattheburger.backend.domain.enums.PaymentStatus;
import com.whattheburger.backend.domain.order.Order;
import com.whattheburger.backend.integration.support.AbstractStripeWebhookIntegrationTest;
import com.whattheburger.backend.security.enums.Role;
import com.whattheburger.backend.service.OrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static com.whattheburger.backend.integration.support.StripeWebhookTestSupport.expectedRefundIdempotencyKey;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultHandlers.print;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class StripeWebhookTest extends AbstractStripeWebhookIntegrationTest {

    @SpyBean
    OrderService orderService;

    @Autowired
    CheckoutService checkoutService;

    @AfterEach
    void resetSpies() {
        Mockito.reset(orderService);
    }

    @Test
    void paymentSuccess_whenOrderSessionIsMissing_successfullyCreatesOrder() throws Exception {
        CountableScenario scenario = saveCountableScenario(50);
        User user = cartTestSupport.saveUser(Role.USER);
        CheckoutAttempt checkoutAttempt = saveCheckoutAttempt(user, scenario, null);
        String checkoutSessionId = checkoutAttempt.getCheckoutSessionId();
        String paymentIntentId = "pi_test_" + UUID.randomUUID().toString().replace("-", "");

        long prevOrderCount = orderRepository.count();
        String payload = stripeWebhookTestSupport.buildCheckoutSessionCompletedPayload(
                checkoutSessionId,
                paymentIntentId,
                checkoutAttempt.getCheckoutAttemptId(),
                checkoutAttempt.getOrderSessionId()
        );
        String signature = stripeWebhookTestSupport.signPayload(payload, webhookSecret);

        try (MockedStatic<PaymentIntent> mocked = stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId)) {
            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
                    .andExpect(status().isOk());
        }

        assertOrderCreated(checkoutSessionId, user, scenario.store(), prevOrderCount);
    }

    @DisplayName("Redis 주문 세션이 삭제되어도 주문이 생성된다")
    @Test
    void paymentSuccess_whenOrderSessionDeletedFromRedis_successfullyCreatesOrder() throws Exception {
        CountableScenario scenario = saveCountableScenario(50);
        User user = cartTestSupport.saveUser(Role.USER);
        CheckoutAttempt checkoutAttempt = saveCheckoutAttempt(user, scenario, null);
        saveOrderSessionToRedis(checkoutAttempt, scenario, user);
        orderSessionStorage.remove(checkoutAttempt.getOrderSessionId());

        String checkoutSessionId = checkoutAttempt.getCheckoutSessionId();
        String paymentIntentId = "pi_test_" + UUID.randomUUID().toString().replace("-", "");

        long prevOrderCount = orderRepository.count();
        String payload = stripeWebhookTestSupport.buildCheckoutSessionCompletedPayload(
                checkoutSessionId,
                paymentIntentId,
                checkoutAttempt.getCheckoutAttemptId(),
                checkoutAttempt.getOrderSessionId()
        );
        String signature = stripeWebhookTestSupport.signPayload(payload, webhookSecret);

        try (MockedStatic<PaymentIntent> mocked = stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId)) {
            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
                    .andExpect(status().isOk());
        }

        assertOrderCreated(checkoutSessionId, user, scenario.store(), prevOrderCount);
    }

    @DisplayName("Webhook 주문 처리 실패 후 재요청 시 정상적으로 주문이 생성된다")
    @Test
    void paymentSuccess_whenFirstWebhookFailsOnRetry_recoverAndCreatesOrder() throws Exception {
        CountableScenario scenario = saveCountableScenario(50);
        User user = cartTestSupport.saveUser(Role.USER);
        CheckoutAttempt checkoutAttempt = saveCheckoutAttempt(user, scenario, null);
        String checkoutSessionId = checkoutAttempt.getCheckoutSessionId();
        String paymentIntentId = "pi_test_" + UUID.randomUUID().toString().replace("-", "");

        long prevOrderCount = orderRepository.count();
        int prevStock = scenario.storeInventory().getCurrentStock();
        Long storeInventoryId = scenario.storeInventory().getId();

        String payload = stripeWebhookTestSupport.buildCheckoutSessionCompletedPayload(
                checkoutSessionId,
                paymentIntentId,
                checkoutAttempt.getCheckoutAttemptId(),
                checkoutAttempt.getOrderSessionId()
        );
        String signature = stripeWebhookTestSupport.signPayload(payload, webhookSecret);

        doThrow(new RuntimeException("simulated server crash"))
                .doCallRealMethod()
                .when(orderService).completePaidOrderWithLock(any(), eq(checkoutSessionId), any());

        try (MockedStatic<PaymentIntent> mocked = stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId)) {

            var result = stripeWebhookTestSupport
                    .postWebhook(mockMvc, payload, signature)
                    .andDo(print());

            verify(orderService, times(1))
                    .completePaidOrderWithLock(
                            any(),
                            eq(checkoutSessionId),
                            any()
                    );

            result.andExpect(status().isInternalServerError());
        }

        assertThat(orderRepository.count()).isEqualTo(prevOrderCount);
        assertThat(orderRepository.findByCheckoutSessionId(checkoutSessionId)).isEmpty();
        assertThat(checkoutAttemptRepository.findById(checkoutAttempt.getCheckoutAttemptId()).orElseThrow()
                .getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(storeInventoryRepository.findById(storeInventoryId).orElseThrow().getCurrentStock())
                .isEqualTo(prevStock);

        try (MockedStatic<PaymentIntent> mocked = stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId)) {
            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
                    .andExpect(status().isOk());
        }

        assertOrderCreated(checkoutSessionId, user, scenario.store(), prevOrderCount);
        assertThat(checkoutAttemptRepository.findById(checkoutAttempt.getCheckoutAttemptId()).orElseThrow()
                .getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
    }

    @DisplayName("동일 결제에 대해 동시 주문 처리 시 주문 1건만 생성되고 PAID 상태를 유지한다")
    @Test
    void completePaidOrderWithLock_whenConcurrentDuplicateRequests_createsOrderOnceWithoutRefund() throws Exception {
        int deductionPerOrder = PRODUCT_QTY * OPTION_QTY * REQUIRED_QTY;
        CountableScenario scenario = saveCountableScenario(deductionPerOrder);
        User user = cartTestSupport.saveUser(Role.USER);
        CheckoutAttempt checkoutAttempt = saveCheckoutAttempt(user, scenario, null);
        String checkoutSessionId = checkoutAttempt.getCheckoutSessionId();
        long prevOrderCount = orderRepository.count();

        int threadCount = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        List<Future<Order>> futures = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            futures.add(executor.submit(() -> {
                startLatch.await();
                return orderService.completePaidOrderWithLock(checkoutAttempt, checkoutSessionId, null);
            }));
        }
        startLatch.countDown();

        List<Order> results = new ArrayList<>();
        for (Future<Order> future : futures) {
            // NonRetryableOrderProcessingException here would mean the duplicate request triggered a refund
            results.add(future.get(10, TimeUnit.SECONDS));
        }
        executor.shutdown();

        assertThat(results).filteredOn(Objects::nonNull).hasSize(1);
        assertOrderCreated(checkoutSessionId, user, scenario.store(), prevOrderCount);
        assertThat(checkoutAttemptRepository.findById(checkoutAttempt.getCheckoutAttemptId()).orElseThrow()
                .getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(storeInventoryRepository.findById(scenario.storeInventory().getId()).orElseThrow()
                .getCurrentStock()).isZero();
    }

    @DisplayName("동일 Webhook을 순차적으로 수신해도 주문 1건만 생성되고 재고는 1회 차감된다")
    @Test
    void sequentialDuplicateWebhook_createsOneOrderAndDeductsStockOnce() throws Exception {
        int deductionPerOrder = PRODUCT_QTY * OPTION_QTY * REQUIRED_QTY;
        int initialStock = 50;
        CountableScenario scenario = saveCountableScenario(initialStock);
        User user = cartTestSupport.saveUser(Role.USER);
        CheckoutAttempt checkoutAttempt = saveCheckoutAttempt(user, scenario, null);
        String checkoutSessionId = checkoutAttempt.getCheckoutSessionId();
        String paymentIntentId = "pi_test_" + UUID.randomUUID().toString().replace("-", "");

        long prevOrderCount = orderRepository.count();
        String payload = stripeWebhookTestSupport.buildCheckoutSessionCompletedPayload(
                checkoutSessionId,
                paymentIntentId,
                checkoutAttempt.getCheckoutAttemptId(),
                checkoutAttempt.getOrderSessionId()
        );
        String signature = stripeWebhookTestSupport.signPayload(payload, webhookSecret);

        try (MockedStatic<PaymentIntent> mocked = stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId)) {
            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
                    .andExpect(status().isOk());
            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
                    .andExpect(status().isOk());
        }

        assertOrderCreated(checkoutSessionId, user, scenario.store(), prevOrderCount);
        assertThat(storeInventoryRepository.findById(scenario.storeInventory().getId()).orElseThrow()
                .getCurrentStock()).isEqualTo(initialStock - deductionPerOrder);
        assertThat(checkoutAttemptRepository.findById(checkoutAttempt.getCheckoutAttemptId()).orElseThrow()
                .getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
    }

    @DisplayName("정상 주문으로 재고가 소진된 뒤 Webhook 재요청 시 환불하지 않는다")
    @Test
    void duplicateWebhook_afterSuccessfulOrderWithZeroStock_doesNotRefund() throws Exception {
        int deductionPerOrder = PRODUCT_QTY * OPTION_QTY * REQUIRED_QTY;
        CountableScenario scenario = saveCountableScenario(deductionPerOrder);
        User user = cartTestSupport.saveUser(Role.USER);
        CheckoutAttempt checkoutAttempt = saveCheckoutAttempt(user, scenario, null);
        String checkoutSessionId = checkoutAttempt.getCheckoutSessionId();
        String paymentIntentId = "pi_test_" + UUID.randomUUID().toString().replace("-", "");

        long prevOrderCount = orderRepository.count();
        Long storeInventoryId = scenario.storeInventory().getId();
        String payload = stripeWebhookTestSupport.buildCheckoutSessionCompletedPayload(
                checkoutSessionId,
                paymentIntentId,
                checkoutAttempt.getCheckoutAttemptId(),
                checkoutAttempt.getOrderSessionId()
        );
        String signature = stripeWebhookTestSupport.signPayload(payload, webhookSecret);

        try (MockedStatic<PaymentIntent> paymentIntentMock =
                     stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId)) {
            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
                    .andExpect(status().isOk());
        }

        assertOrderCreated(checkoutSessionId, user, scenario.store(), prevOrderCount);
        assertThat(storeInventoryRepository.findById(storeInventoryId).orElseThrow().getCurrentStock()).isZero();
        assertThat(checkoutAttemptRepository.findById(checkoutAttempt.getCheckoutAttemptId()).orElseThrow()
                .getPaymentStatus()).isEqualTo(PaymentStatus.PAID);

        try (MockedStatic<PaymentIntent> paymentIntentMock =
                     stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId);
             MockedStatic<Refund> refundMock = stripeWebhookTestSupport.mockRefundCreateSuccess()) {

            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
                    .andExpect(status().isOk());

            refundMock.verify(
                    () -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class)),
                    times(0)
            );
        }

        assertThat(orderRepository.count()).isEqualTo(prevOrderCount + 1);
        assertThat(storeInventoryRepository.findById(storeInventoryId).orElseThrow().getCurrentStock()).isZero();
        assertThat(checkoutAttemptRepository.findById(checkoutAttempt.getCheckoutAttemptId()).orElseThrow()
                .getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
    }

    @DisplayName("동일 결제의 Webhook을 동시에 처리해도 주문 1건 생성 및 재고 1회 차감")
    @Test
    void concurrentDuplicateWebhooks_createAtMostOneOrder() throws Exception {
        int deductionPerOrder = PRODUCT_QTY * OPTION_QTY * REQUIRED_QTY;
        int initialStock = 50;
        CountableScenario scenario = saveCountableScenario(initialStock);
        User user = cartTestSupport.saveUser(Role.USER);
        CheckoutAttempt checkoutAttempt = saveCheckoutAttempt(user, scenario, null);
        String checkoutSessionId = checkoutAttempt.getCheckoutSessionId();
        String paymentIntentId = "pi_test_" + UUID.randomUUID().toString().replace("-", "");

        long prevOrderCount = orderRepository.count();

        Session session = mock(Session.class);
        when(session.getId()).thenReturn(checkoutSessionId);
        when(session.getPaymentIntent()).thenReturn(paymentIntentId);
        when(session.getMetadata()).thenReturn(Map.of(
                "checkoutAttemptId", checkoutAttempt.getCheckoutAttemptId().toString(),
                "orderSessionId", checkoutAttempt.getOrderSessionId().toString()
        ));
        Event event = mock(Event.class);

        int threadCount = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            futures.add(executor.submit(() -> {
                startLatch.await();
                try (MockedStatic<PaymentIntent> mocked =
                             stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId)) {
                    checkoutService.handleCheckoutSessionCompleted(event, session);
                }
                return null;
            }));
        }
        startLatch.countDown();

        for (Future<Void> future : futures) {
            future.get(30, TimeUnit.SECONDS);
        }
        executor.shutdown();

        assertThat(orderRepository.count()).isEqualTo(prevOrderCount + 1);
        assertThat(orderRepository.findByCheckoutSessionId(checkoutSessionId)).isPresent();
        assertThat(checkoutAttemptRepository.findById(checkoutAttempt.getCheckoutAttemptId()).orElseThrow()
                .getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(storeInventoryRepository.findById(scenario.storeInventory().getId()).orElseThrow()
                .getCurrentStock()).isEqualTo(initialStock - deductionPerOrder);
    }

    @DisplayName("환불 실패 후 Webhook 재요청 시 동일 멱등성 키로 환불을 재시도하고 성공 시 REFUNDED 상태로 전환된다")
    @Test
    void insufficientStock_refundFailsThenWebhookRetry_usesSameIdempotencyKey() throws Exception {
        int initialStock = 5;
        CountableScenario scenario = saveCountableScenario(initialStock);
        User user = cartTestSupport.saveUser(Role.USER);
        CheckoutAttempt checkoutAttempt = saveCheckoutAttempt(user, scenario, null);
        String checkoutSessionId = checkoutAttempt.getCheckoutSessionId();
        String paymentIntentId = "pi_test_" + UUID.randomUUID().toString().replace("-", "");

        long prevOrderCount = orderRepository.count();
        Long storeInventoryId = scenario.storeInventory().getId();

        String payload = stripeWebhookTestSupport.buildCheckoutSessionCompletedPayload(
                checkoutSessionId,
                paymentIntentId,
                checkoutAttempt.getCheckoutAttemptId(),
                checkoutAttempt.getOrderSessionId()
        );
        String signature = stripeWebhookTestSupport.signPayload(payload, webhookSecret);

        String expectedIdempotencyKey = expectedRefundIdempotencyKey(paymentIntentId);

        try (MockedStatic<PaymentIntent> paymentIntentMock =
                     stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId);
             MockedStatic<Refund> refundMock = stripeWebhookTestSupport.mockRefundCreateFailThenSuccess()) {

            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
                    .andExpect(status().isInternalServerError());

            assertThat(orderRepository.count()).isEqualTo(prevOrderCount);
            assertThat(orderRepository.findByCheckoutSessionId(checkoutSessionId)).isEmpty();
            assertThat(storeInventoryRepository.findById(storeInventoryId).orElseThrow().getCurrentStock())
                    .isEqualTo(initialStock);
            assertThat(checkoutAttemptRepository.findById(checkoutAttempt.getCheckoutAttemptId()).orElseThrow()
                    .getPaymentStatus()).isEqualTo(PaymentStatus.REFUND_PENDING);

            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
                    .andExpect(status().isOk());

            assertThat(orderRepository.count()).isEqualTo(prevOrderCount);
            assertThat(orderRepository.findByCheckoutSessionId(checkoutSessionId)).isEmpty();
            assertThat(storeInventoryRepository.findById(storeInventoryId).orElseThrow().getCurrentStock())
                    .isEqualTo(initialStock);
            assertThat(checkoutAttemptRepository.findById(checkoutAttempt.getCheckoutAttemptId()).orElseThrow()
                    .getPaymentStatus()).isEqualTo(PaymentStatus.REFUNDED);

            ArgumentCaptor<RequestOptions> requestOptionsCaptor = ArgumentCaptor.forClass(RequestOptions.class);
            refundMock.verify(
                    () -> Refund.create(any(RefundCreateParams.class), requestOptionsCaptor.capture()),
                    times(2)
            );
            assertThat(requestOptionsCaptor.getAllValues())
                    .extracting(RequestOptions::getIdempotencyKey)
                    .containsOnly(expectedIdempotencyKey);
        }

        try (MockedStatic<PaymentIntent> paymentIntentMock =
                     stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId);
             MockedStatic<Refund> refundMock = stripeWebhookTestSupport.mockRefundCreateSuccess()) {

            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
                    .andExpect(status().isOk());

            refundMock.verify(
                    () -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class)),
                    times(0)
            );
        }
    }
}
