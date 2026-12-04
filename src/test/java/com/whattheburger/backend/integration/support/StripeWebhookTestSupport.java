package com.whattheburger.backend.integration.support;

import com.stripe.exception.ApiException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.PaymentMethod;
import com.stripe.model.Refund;
import com.stripe.net.RequestOptions;
import com.stripe.net.Webhook;
import com.stripe.param.PaymentIntentRetrieveParams;
import com.stripe.param.RefundCreateParams;
import org.mockito.MockedStatic;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@Component
public class StripeWebhookTestSupport {

    public String buildCheckoutSessionCompletedPayload(
            String checkoutSessionId,
            String paymentIntentId,
            UUID checkoutAttemptId,
            UUID orderSessionId
    ) {
        String eventId = "evt_test_" + UUID.randomUUID().toString().replace("-", "");
        return """
                {
                  "id": "%s",
                  "object": "event",
                  "api_version": "2025-03-31.basil",
                  "created": 1710000000,
                  "type": "checkout.session.completed",
                  "data": {
                    "object": {
                      "id": "%s",
                      "object": "checkout.session",
                      "payment_intent": "%s",
                      "metadata": {
                        "checkoutAttemptId": "%s",
                        "orderSessionId": "%s"
                      }
                    }
                  }
                }
                """.formatted(
                eventId,
                checkoutSessionId,
                paymentIntentId,
                checkoutAttemptId,
                orderSessionId
        );
    }

    public String signPayload(String payload, String webhookSecret) {
        try {
            long timestamp = System.currentTimeMillis() / 1000;
            String payloadToSign = timestamp + "." + payload;
            String signature = Webhook.Util.computeHmacSha256(webhookSecret, payloadToSign);
            return "t=" + timestamp + ",v1=" + signature;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign webhook payload", e);
        }
    }

    public MockedStatic<PaymentIntent> mockPaymentIntentRetrieve(String paymentIntentId) {
        MockedStatic<PaymentIntent> mockedStatic = mockStatic(PaymentIntent.class);
        PaymentIntent paymentIntent = mock(PaymentIntent.class);
        PaymentMethod paymentMethod = mock(PaymentMethod.class);

        when(paymentIntent.getPaymentMethodObject()).thenReturn(paymentMethod);
        when(paymentIntent.getId()).thenReturn(paymentIntentId);

        mockedStatic.when(() -> PaymentIntent.retrieve(
                anyString(),
                any(PaymentIntentRetrieveParams.class),
                isNull()
        )).thenReturn(paymentIntent);

        return mockedStatic;
    }

    public ResultActions postWebhook(MockMvc mockMvc, String payload, String signature) throws Exception {
        return mockMvc.perform(post("/api/v1/checkout/webhook")
                .header("Stripe-Signature", signature)
                .contentType(MediaType.APPLICATION_JSON)
                .content(payload));
    }

    public static String expectedRefundIdempotencyKey(String paymentIntentId) {
        return "refund:" + paymentIntentId;
    }

    public MockedStatic<Refund> mockRefundCreateSuccess() {
        MockedStatic<Refund> mockedStatic = mockStatic(Refund.class);
        Refund refund = mock(Refund.class);
        mockedStatic.when(() -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenReturn(refund);
        return mockedStatic;
    }

    public MockedStatic<Refund> mockRefundCreateFailThenSuccess() {
        MockedStatic<Refund> mockedStatic = mockStatic(Refund.class);
        Refund refund = mock(Refund.class);
        ApiException failure = new ApiException(
                "simulated refund API failure",
                "req_test_refund",
                "api_error",
                500,
                null
        );
        mockedStatic.when(() -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenThrow(failure)
                .thenReturn(refund);
        return mockedStatic;
    }
}
