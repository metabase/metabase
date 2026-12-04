import { createHmac, timingSafeEqual } from "node:crypto";

export type JwtClaims = Record<string, unknown>;

export type JwtVerification =
  | { ok: true; claims: JwtClaims }
  | { ok: false; reason: string };

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null && !Array.isArray(value);

const encodeJson = (value: unknown): string =>
  Buffer.from(JSON.stringify(value)).toString("base64url");

function decodeJson(segment: string): unknown {
  try {
    return JSON.parse(Buffer.from(segment, "base64url").toString("utf8"));
  } catch {
    return undefined;
  }
}

const hmac = (signingInput: string, secret: string): Buffer =>
  createHmac("sha256", secret).update(signingInput).digest();

export function signHs256(claims: JwtClaims, secret: string): string {
  const signingInput = `${encodeJson({ alg: "HS256", typ: "JWT" })}.${encodeJson(claims)}`;
  return `${signingInput}.${hmac(signingInput, secret).toString("base64url")}`;
}

export function verifyHs256(token: string, secret: string): JwtVerification {
  const [encodedHeader, encodedClaims, encodedSignature, ...rest] =
    token.split(".");
  if (
    encodedHeader === undefined ||
    encodedClaims === undefined ||
    encodedSignature === undefined ||
    rest.length > 0
  ) {
    return { ok: false, reason: "The token is not a JWT." };
  }

  const header = decodeJson(encodedHeader);
  if (!isRecord(header)) {
    return { ok: false, reason: "The token's header is not JSON." };
  }
  if (header.alg !== "HS256") {
    return {
      ok: false,
      reason: `The token must be signed with HS256, not ${String(header.alg)}.`,
    };
  }

  const expected = hmac(`${encodedHeader}.${encodedClaims}`, secret);
  const actual = Buffer.from(encodedSignature, "base64url");
  if (actual.length !== expected.length || !timingSafeEqual(actual, expected)) {
    return {
      ok: false,
      reason: "The signature doesn't match JWT_SHARED_SECRET.",
    };
  }

  const claims = decodeJson(encodedClaims);
  if (!isRecord(claims)) {
    return { ok: false, reason: "The token's claims are not a JSON object." };
  }
  return { ok: true, claims };
}
