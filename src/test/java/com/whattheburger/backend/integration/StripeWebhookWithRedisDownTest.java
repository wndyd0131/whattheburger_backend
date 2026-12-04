package com.whattheburger.backend.integration;

import com.stripe.model.PaymentIntent;
import com.whattheburger.backend.domain.User;
import com.whattheburger.backend.domain.checkout.CheckoutAttempt;
import com.whattheburger.backend.integration.support.AbstractStripeWebhookIntegrationTest;
import com.whattheburger.backend.security.enums.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.mockito.MockedStatic;
import org.junit.jupiter.api.Test;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.UUID;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Redis container stop/start tests isolated from {@link StripeWebhookTest}
 * so shared Spring Redis connections are not affected during the main webhook suite.
 */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public class StripeWebhookWithRedisDownTest extends AbstractStripeWebhookIntegrationTest {

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> dedicatedRedis =
            new GenericContainer<>(
                    DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379)
                    .waitingFor(Wait.forListeningPort());

    @DisplayName("Redis 서버 중단 상태에서도 Webhook을 통해 주문이 정상적으로 생성된다")
    @Test
    void paymentSuccess_whenRedisIsUnavailable_successfullyCreatesOrder() throws Exception {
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

        dedicatedRedis.stop();

        try (MockedStatic<PaymentIntent> mocked = stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId)) {
            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
                    .andExpect(status().isOk());
        }

        assertOrderCreated(checkoutSessionId, user, scenario.store(), prevOrderCount);
    }

//    @Test
//    void paymentSuccess_whenRedisDownDuringCartCleanup_stillCreatesOrder() throws Exception {
//        CountableScenario scenario = saveCountableScenario(50);
//        User user = cartTestSupport.saveUser(Role.USER);
//        UUID cartSessionId = UUID.randomUUID();
//        CheckoutAttempt checkoutAttempt = saveCheckoutAttempt(user, scenario, cartSessionId);
//        String checkoutSessionId = checkoutAttempt.getCheckoutSessionId();
//        String paymentIntentId = "pi_test_" + UUID.randomUUID().toString().replace("-", "");
//
//        long prevOrderCount = orderRepository.count();
//        String payload = stripeWebhookTestSupport.buildCheckoutSessionCompletedPayload(
//                checkoutSessionId,
//                paymentIntentId,
//                checkoutAttempt.getCheckoutAttemptId(),
//                checkoutAttempt.getOrderSessionId()
//        );
//        String signature = stripeWebhookTestSupport.signPayload(payload, webhookSecret);
//
//        redisContainer().stop();
//
//        try (MockedStatic<PaymentIntent> mocked = stripeWebhookTestSupport.mockPaymentIntentRetrieve(paymentIntentId)) {
//            stripeWebhookTestSupport.postWebhook(mockMvc, payload, signature)
//                    .andExpect(status().isInternalServerError());
//        } finally {
//            if (!redisContainer().isRunning()) {
//                redisContainer().start();
//            }
//        }
//
//        assertOrderCreated(checkoutSessionId, user, scenario.store(), prevOrderCount);
//    }
}
