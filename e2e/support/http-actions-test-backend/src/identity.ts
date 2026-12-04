import type { IncomingMessage } from "node:http";

import {
  type JWTPayload,
  decodeProtectedHeader,
  errors,
  jwtVerify,
} from "jose";

import type { Config } from "./config.ts";

export type JwtClaims = JWTPayload;

export const IDENTITY_HEADER = "x-metabase-identity";
export const TOKEN_USE_CLAIM = "metabase/token_use";
export const TOKEN_USE = "http-action-identity";

const CLOCK_SKEW_SECONDS = 60;

export type IdentityResult =
  | { status: "absent" }
  | { status: "valid"; claims: JwtClaims }
  | { status: "invalid"; reason: string };

export type IdentityUser = {
  email: unknown;
  first_name: unknown;
  last_name: unknown;
  groups: unknown;
};

const nowSeconds = (): number => Math.floor(Date.now() / 1000);

function requestHost(req: IncomingMessage): string {
  return req.headers.host ?? "";
}

function requestHostname(req: IncomingMessage): string {
  return new URL(`http://${requestHost(req)}`).hostname;
}

function checkClaims(
  claims: JwtClaims,
  req: IncomingMessage,
  now: number,
): string | undefined {
  if (claims[TOKEN_USE_CLAIM] !== TOKEN_USE) {
    return `The ${TOKEN_USE_CLAIM} claim must be ${TOKEN_USE}, which keeps the token from being a Metabase login.`;
  }
  if (typeof claims.iat !== "number" || claims.iat > now + CLOCK_SKEW_SECONDS) {
    return "The token's iat claim is missing or in the future.";
  }
  if (claims.htm !== req.method) {
    return `The htm claim is ${JSON.stringify(claims.htm)}, not ${JSON.stringify(req.method)}.`;
  }

  if (typeof claims.htu !== "string" || !URL.canParse(claims.htu)) {
    return "The htu claim is missing or not a URL.";
  }
  // RFC 9449: htu is the target URI without its query and fragment.
  const htu = new URL(claims.htu);
  const requestPath = new URL(req.url ?? "/", "http://placeholder").pathname;
  if (htu.search !== "" || htu.hash !== "") {
    return "The htu claim must not carry a query or fragment.";
  }
  if (htu.host !== requestHost(req) || htu.pathname !== requestPath) {
    return `The htu claim is ${claims.htu}, not this request's URL.`;
  }
  return undefined;
}

function failureReason(
  error: unknown,
  token: string,
  audience: string,
): string {
  if (error instanceof errors.JOSEAlgNotAllowed) {
    const { alg } = decodeProtectedHeader(token);
    return `The token must be signed with HS256, not ${String(alg)}.`;
  }
  if (error instanceof errors.JWSSignatureVerificationFailed) {
    return "The signature doesn't match JWT_SHARED_SECRET.";
  }
  if (error instanceof errors.JWTExpired) {
    return "The token has expired or has no exp claim.";
  }
  if (error instanceof errors.JWSInvalid) {
    return error.message === "Invalid Compact JWS"
      ? "The token is not a JWT."
      : "The token's header is not JSON.";
  }
  if (error instanceof errors.JWTInvalid) {
    return "The token's claims are not a JSON object.";
  }
  if (error instanceof errors.JWTClaimValidationFailed) {
    return error.claim === "aud"
      ? `The aud claim is ${JSON.stringify(error.payload.aud)}, not ${JSON.stringify(audience)}.`
      : "The token has expired or has no exp claim.";
  }
  return error instanceof Error ? error.message : String(error);
}

export async function verifyIdentity(
  req: IncomingMessage,
  config: Config,
  now = nowSeconds(),
): Promise<IdentityResult> {
  const token = req.headers[IDENTITY_HEADER];
  if (token === undefined) {
    return { status: "absent" };
  }
  if (typeof token !== "string") {
    return {
      status: "invalid",
      reason: `More than one ${IDENTITY_HEADER} header.`,
    };
  }

  const audience = config.expectedAudience ?? requestHostname(req);
  try {
    const { payload } = await jwtVerify(
      token,
      new TextEncoder().encode(config.jwtSharedSecret),
      {
        algorithms: ["HS256"],
        audience,
        requiredClaims: ["exp"],
        currentDate: new Date(now * 1000),
      },
    );
    const problem = checkClaims(payload, req, now);
    return problem === undefined
      ? { status: "valid", claims: payload }
      : { status: "invalid", reason: problem };
  } catch (error) {
    return { status: "invalid", reason: failureReason(error, token, audience) };
  }
}

export function identityUser(claims: JwtClaims, config: Config): IdentityUser {
  return {
    email: claims[config.jwtAttributeEmail],
    first_name: claims[config.jwtAttributeFirstName],
    last_name: claims[config.jwtAttributeLastName],
    groups: claims[config.jwtAttributeGroups],
  };
}
