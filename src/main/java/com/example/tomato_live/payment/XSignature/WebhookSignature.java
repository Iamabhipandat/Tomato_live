
package com.example.tomato_live.payment.XSignature;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

public class WebhookSignature {

    public static void main(String[] args) throws Exception {

        String secret = "whsec_aiopen_r2_test";

        String timestamp = String.valueOf(
                System.currentTimeMillis() / 1000
        );

      String body = "{\"id\":\"capacity-payment-160-03\","
        + "\"type\":\"payment.succeeded\","
        + "\"data\":{\"order_id\":\"ae754de8-c48a-49a4-9357-807c64521a60\","
        + "\"amount\":300.00}}";

        String payload = timestamp + "." + body;

        Mac mac = Mac.getInstance("HmacSHA256");

        SecretKeySpec key = new SecretKeySpec(
                secret.getBytes(StandardCharsets.UTF_8),
                "HmacSHA256"
        );

        mac.init(key);

        byte[] hash = mac.doFinal(
                payload.getBytes(StandardCharsets.UTF_8)
        );

        String signature = HexFormat.of().formatHex(hash);

        System.out.println("BODY:");
        System.out.println(body);

        System.out.println("X-Signature:");
        System.out.println("t=" + timestamp + ",v1=" + signature);
    }
}
