import { createHmac } from "node:crypto";
import test from "node:test";
import assert from "node:assert/strict";

process.env.JWT_SECRET ||= "unit-test-jwt-secret-16";
process.env.DATABASE_URL ||= "postgres://127.0.0.1:5432/muse";
process.env.PUBLIC_URL ||= "http://127.0.0.1:8080";
process.env.STORAGE_DRIVER ||= "fs";

test("verifyCreemSignature accepts a correct HMAC-SHA256 hex signature", async () => {
  const { verifyCreemSignature } = await import("./billing.js");
  const secret = "whsec_test_secret";
  const body = JSON.stringify({ eventType: "subscription.paid", object: { id: "sub_1" } });
  const signature = createHmac("sha256", secret).update(body).digest("hex");
  assert.equal(verifyCreemSignature(body, signature, secret), true);
  assert.equal(verifyCreemSignature(body, signature.toUpperCase(), secret), true);
});

test("verifyCreemSignature rejects wrong secrets, bad signatures, and missing values", async () => {
  const { verifyCreemSignature } = await import("./billing.js");
  const secret = "whsec_test_secret";
  const body = '{"eventType":"subscription.paid"}';
  const signature = createHmac("sha256", secret).update(body).digest("hex");
  assert.equal(verifyCreemSignature(body, signature, "whsec_other"), false);
  assert.equal(verifyCreemSignature(body, "0".repeat(64), secret), false);
  assert.equal(verifyCreemSignature(body, "not-hex", secret), false);
  assert.equal(verifyCreemSignature(body, signature.slice(0, 63), secret), false);
  assert.equal(verifyCreemSignature(body, null, secret), false);
  assert.equal(verifyCreemSignature(body, signature, ""), false);
  // A tampered body must fail even with the original signature.
  assert.equal(verifyCreemSignature(body + " ", signature, secret), false);
});

test("mapCreemStatus maps every Creem subscription status", async () => {
  const { mapCreemStatus } = await import("./billing.js");
  assert.equal(mapCreemStatus("active"), "active");
  assert.equal(mapCreemStatus("trialing"), "trialing");
  assert.equal(mapCreemStatus("past_due"), "past_due");
  assert.equal(mapCreemStatus("unpaid"), "past_due");
  assert.equal(mapCreemStatus("paused"), "past_due");
  assert.equal(mapCreemStatus("canceled"), "canceled");
  assert.equal(mapCreemStatus("expired"), "canceled");
  assert.equal(mapCreemStatus("something_new"), "past_due");
});

const subscriptionEventObject = {
  id: "sub_6pC2lNB6joCRQIZ1aMrTpi",
  object: "subscription",
  product: {
    id: "prod_d1AY2Sadk9YAvLI0pj97f",
    object: "product",
    name: "Monthly",
  },
  customer: {
    id: "cust_1OcIK1GEuVvXZwD19tjq2z",
    object: "customer",
    email: "customer@example.com",
  },
  collection_method: "charge_automatically",
  status: "active",
  current_period_start_date: "2024-10-12T11:58:38.000Z",
  current_period_end_date: "2024-11-12T11:58:38.000Z",
  canceled_at: null,
  metadata: { user_id: "11111111-2222-3333-4444-555555555555" },
  mode: "prod",
};

test("parseCreemSubscription handles subscription.* event objects", async () => {
  const { parseCreemSubscription } = await import("./billing.js");
  const sub = parseCreemSubscription(subscriptionEventObject);
  assert.ok(sub);
  assert.equal(sub.id, "sub_6pC2lNB6joCRQIZ1aMrTpi");
  assert.equal(sub.status, "active");
  assert.equal(sub.productId, "prod_d1AY2Sadk9YAvLI0pj97f");
  assert.equal(sub.customerId, "cust_1OcIK1GEuVvXZwD19tjq2z");
  assert.equal(sub.customerEmail, "customer@example.com");
  assert.equal(sub.currentPeriodEnd?.toISOString(), "2024-11-12T11:58:38.000Z");
  assert.equal(sub.metadata.user_id, "11111111-2222-3333-4444-555555555555");
});

test("parseCreemSubscription handles checkout.completed embedded ids", async () => {
  const { parseCreemSubscription } = await import("./billing.js");
  const sub = parseCreemSubscription({
    ...subscriptionEventObject,
    product: "prod_d1AY2Sadk9YAvLI0pj97f",
    customer: "cust_1OcIK1GEuVvXZwD19tjq2z",
  });
  assert.ok(sub);
  assert.equal(sub.productId, "prod_d1AY2Sadk9YAvLI0pj97f");
  assert.equal(sub.customerId, "cust_1OcIK1GEuVvXZwD19tjq2z");
  assert.equal(sub.customerEmail, null);
});

test("parseCreemSubscription rejects junk and tolerates a bad period date", async () => {
  const { parseCreemSubscription } = await import("./billing.js");
  assert.equal(parseCreemSubscription(null), null);
  assert.equal(parseCreemSubscription("sub_1"), null);
  assert.equal(parseCreemSubscription({ object: "subscription" }), null);
  const sub = parseCreemSubscription({
    ...subscriptionEventObject,
    current_period_end_date: "not-a-date",
  });
  assert.ok(sub);
  assert.equal(sub.currentPeriodEnd, null);
});
