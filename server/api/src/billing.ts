import { createHmac, timingSafeEqual } from "node:crypto";
import Stripe from "stripe";
import { env } from "./env.js";
import { findUserByEmail, sql, type UserRow } from "./db.js";
import { HttpError } from "./http.js";

let stripeClient: Stripe | null = null;

export function stripe(): Stripe {
  if (env.billingMode !== "stripe") {
    throw new HttpError(503, "billing_unconfigured", "Stripe is not configured on this server");
  }
  if (!stripeClient) {
    stripeClient = new Stripe(env.stripeSecretKey);
  }
  return stripeClient;
}

function mapStatus(status: Stripe.Subscription.Status): string {
  switch (status) {
    case "active":
      return "active";
    case "trialing":
      return "trialing";
    case "past_due":
    case "unpaid":
      return "past_due";
    case "canceled":
    case "incomplete_expired":
      return "canceled";
    default:
      return "past_due";
  }
}

function unixDate(seconds: number | null | undefined): Date | null {
  if (!seconds) return null;
  return new Date(seconds * 1000);
}

function periodEnd(sub: Stripe.Subscription): Date | null {
  const direct = (sub as Stripe.Subscription & { current_period_end?: number }).current_period_end;
  if (direct) return unixDate(direct);
  const item = sub.items?.data?.[0] as { current_period_end?: number } | undefined;
  return unixDate(item?.current_period_end);
}

export async function applyStripeSubscription(
  userId: string,
  customerId: string | null,
  sub: Stripe.Subscription,
): Promise<void> {
  const status = mapStatus(sub.status);
  const period = periodEnd(sub);
  const trialEnd = unixDate(sub.trial_end);
  await sql`
    update users set
      subscription_status = ${status},
      stripe_customer_id = coalesce(${customerId}, stripe_customer_id),
      stripe_subscription_id = ${sub.id},
      subscription_current_period_end = ${period},
      trial_ends_at = case
        when ${trialEnd}::timestamptz is not null then ${trialEnd}
        else trial_ends_at
      end
    where id = ${userId}::uuid
  `;
}

export async function userIdForStripeCustomer(customerId: string): Promise<string | null> {
  const rows = await sql<{ id: string }[]>`
    select id from users where stripe_customer_id = ${customerId}
  `;
  return rows[0]?.id ?? null;
}

export async function extendStubTrial(user: UserRow): Promise<Date> {
  if (env.billingMode !== "stub") {
    throw new HttpError(400, "stripe_required", "Trials are managed in Stripe when billing keys are set.");
  }
  if (user.subscription_status === "active") {
    throw new HttpError(400, "already_subscribed", "This account is already on the local $5 subscription.");
  }
  const currentEnd = new Date(user.trial_ends_at).getTime();
  const start = user.subscription_status === "trialing" && currentEnd > Date.now() ? currentEnd : Date.now();
  const trialEnds = new Date(start + env.trialDays * 24 * 60 * 60 * 1000);
  await sql`
    update users set
      subscription_status = 'trialing',
      trial_ends_at = ${trialEnds}
    where id = ${user.id}
  `;
  return trialEnds;
}

export async function activateStub(user: UserRow): Promise<void> {
  if (env.billingMode !== "stub") {
    throw new HttpError(400, "stripe_required", "This server uses Stripe. Subscribe from the billing page.");
  }
  const periodEnd = new Date(Date.now() + 32 * 24 * 60 * 60 * 1000);
  await sql`
    update users set
      subscription_status = 'active',
      stripe_customer_id = coalesce(stripe_customer_id, ${"stub_" + user.id}),
      stripe_subscription_id = ${"stub_sub_" + user.id},
      subscription_current_period_end = ${periodEnd}
    where id = ${user.id}
  `;
}

export async function cancelStub(user: UserRow): Promise<void> {
  if (env.billingMode !== "stub") {
    throw new HttpError(400, "stripe_required", "Manage the subscription in the Stripe customer portal.");
  }
  const trialOpen = new Date(user.trial_ends_at).getTime() > Date.now();
  const status = trialOpen ? "trialing" : "canceled";
  await sql`
    update users set subscription_status = ${status}
    where id = ${user.id}
  `;
}

// ---- Creem (merchant of record) ----
// Creem sells the subscription as the legal seller, so a mainland
// individual needs no company: payouts go to Alipay. The API is plain
// REST (https://api.creem.io, test: https://test-api.creem.io), auth via
// the x-api-key header. Webhooks carry a `creem-signature` header: bare
// lowercase hex HMAC-SHA256 of the raw body, keyed with the webhook
// secret. Docs: https://docs.creem.io (llms-full.txt).

export interface CreemSubscription {
  id: string;
  status: string;
  productId: string | null;
  customerId: string | null;
  customerEmail: string | null;
  currentPeriodEnd: Date | null;
  metadata: Record<string, unknown>;
}

function asRecord(value: unknown): Record<string, unknown> | null {
  return typeof value === "object" && value !== null && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : null;
}

function asId(value: unknown): string | null {
  if (typeof value === "string" && value.length > 0) return value;
  const id = asRecord(value)?.id;
  return typeof id === "string" && id.length > 0 ? id : null;
}

function asDate(value: unknown): Date | null {
  if (typeof value !== "string") return null;
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? null : date;
}

/** Normalize a Creem subscription payload. In checkout.completed the
 *  embedded subscription carries product/customer as plain ids; in
 *  subscription.* events they are full objects. */
export function parseCreemSubscription(raw: unknown): CreemSubscription | null {
  const rec = asRecord(raw);
  if (!rec) return null;
  const id = asId(rec.id);
  if (!id) return null;
  const customerRec = asRecord(rec.customer);
  const email = customerRec?.email;
  return {
    id,
    status: typeof rec.status === "string" ? rec.status : "",
    productId: asId(rec.product),
    customerId: asId(rec.customer),
    customerEmail: typeof email === "string" ? email : null,
    currentPeriodEnd: asDate(rec.current_period_end_date),
    metadata: asRecord(rec.metadata) ?? {},
  };
}

export function mapCreemStatus(
  status: string,
): "active" | "trialing" | "past_due" | "canceled" {
  switch (status) {
    case "active":
      return "active";
    case "trialing":
      return "trialing";
    case "past_due":
    case "unpaid":
    case "paused":
      return "past_due";
    case "canceled":
    case "expired":
      return "canceled";
    default:
      return "past_due";
  }
}

/** Verify the `creem-signature` header: bare lowercase hex HMAC-SHA256
 *  of the raw request body, keyed with the webhook secret as a UTF-8
 *  string. No prefix, no timestamp. */
export function verifyCreemSignature(
  rawBody: string,
  signature: string | null | undefined,
  secret: string,
): boolean {
  if (!secret || !signature) return false;
  if (!/^[0-9a-f]{64}$/i.test(signature)) return false;
  const expected = createHmac("sha256", secret).update(rawBody).digest();
  const actual = Buffer.from(signature, "hex");
  if (expected.length !== actual.length) return false;
  return timingSafeEqual(expected, actual);
}

function creemBase(): string {
  if (env.billingMode !== "creem") {
    throw new HttpError(503, "billing_unconfigured", "Creem is not configured on this server");
  }
  return env.creemApiBase;
}

async function creemFetch(path: string, init?: RequestInit): Promise<unknown> {
  const res = await fetch(`${creemBase()}${path}`, {
    ...init,
    headers: {
      "x-api-key": env.creemApiKey,
      "Content-Type": "application/json",
      ...(init?.headers ?? {}),
    },
    signal: AbortSignal.timeout(15000),
  });
  const body = (await res.json().catch(() => null)) as Record<string, unknown> | null;
  if (!res.ok) {
    const errRec = asRecord(body?.error);
    const message =
      (typeof errRec?.message === "string" && errRec.message) ||
      (typeof body?.message === "string" && body.message) ||
      `Creem request failed (${res.status})`;
    throw new HttpError(502, "creem_error", message);
  }
  return body;
}

/** Create a hosted Creem checkout for the $5/month product. The user pays
 *  on Creem's page and returns to /billing; the subscription itself is
 *  activated by the webhook, not by the redirect. Unlike the Stripe flow,
 *  checkout charges immediately — it does not preserve the remaining
 *  platform trial. */
export async function createCreemCheckout(user: UserRow): Promise<string> {
  const body = (await creemFetch("/v1/checkouts", {
    method: "POST",
    body: JSON.stringify({
      product_id: env.creemProductId,
      request_id: `checkout-${user.id}-${Date.now()}`,
      customer: { email: user.email },
      metadata: { user_id: user.id },
      success_url: `${env.publicUrl}/billing?checkout=success`,
    }),
  })) as Record<string, unknown>;
  const url = body?.checkout_url;
  if (typeof url !== "string" || url.length === 0) {
    throw new HttpError(502, "creem_error", "Creem did not return a checkout URL");
  }
  return url;
}

export async function getCreemSubscription(
  subscriptionId: string,
): Promise<CreemSubscription | null> {
  const body = await creemFetch(
    `/v1/subscriptions?subscription_id=${encodeURIComponent(subscriptionId)}`,
  );
  const raw = asRecord(body)?.data ?? body;
  return parseCreemSubscription(Array.isArray(raw) ? raw[0] : raw);
}

/** Signed-in customer portal link (manage card, invoices, cancel). */
export async function createCreemPortalLink(customerId: string): Promise<string> {
  const body = (await creemFetch("/v1/customers/billing", {
    method: "POST",
    body: JSON.stringify({ customer_id: customerId }),
  })) as Record<string, unknown>;
  const url = body?.customer_portal_link;
  if (typeof url !== "string" || url.length === 0) {
    throw new HttpError(502, "creem_error", "Creem did not return a portal link");
  }
  return url;
}

export async function applyCreemSubscription(
  userId: string,
  customerId: string | null,
  sub: CreemSubscription,
): Promise<void> {
  const status = mapCreemStatus(sub.status);
  await sql`
    update users set
      subscription_status = ${status},
      subscription_source = 'creem',
      creem_customer_id = coalesce(${customerId}, creem_customer_id),
      creem_subscription_id = ${sub.id},
      subscription_current_period_end = ${sub.currentPeriodEnd}
    where id = ${userId}::uuid
  `;
}

export async function userIdForCreemCustomer(customerId: string): Promise<string | null> {
  const rows = await sql<{ id: string }[]>`
    select id from users where creem_customer_id = ${customerId}
  `;
  return rows[0]?.id ?? null;
}

/** Resolve the EchoDay user for a Creem subscription: metadata user_id
 *  first, then the stored Creem customer id, then the customer email. */
export async function userIdForCreemSubscription(
  sub: CreemSubscription,
): Promise<string | null> {
  const metaUser = sub.metadata?.user_id;
  if (typeof metaUser === "string" && metaUser.length > 0) {
    return metaUser;
  }
  if (sub.customerId) {
    const byCustomer = await userIdForCreemCustomer(sub.customerId);
    if (byCustomer) return byCustomer;
  }
  if (sub.customerEmail) {
    const user = await findUserByEmail(sub.customerEmail);
    return user?.id ?? null;
  }
  return null;
}
