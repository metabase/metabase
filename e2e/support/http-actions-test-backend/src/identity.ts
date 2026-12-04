import type { IncomingMessage } from "node:http";

import type { Config } from "./config.ts";
import { type JwtClaims, verifyHs256 } from "./jwt.ts";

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
  config: Config,
  now: number,
): string | undefined {
  if (claims[TOKEN_USE_CLAIM] !== TOKEN_USE) {
    return `The ${TOKEN_USE_CLAIM} claim must be ${TOKEN_USE}, which keeps the token from being a Metabase login.`;
  }
  if (typeof claims.exp !== "number" || now > claims.exp) {
    return "The token has expired or has no exp claim.";
  }
  if (typeof claims.iat !== "number" || claims.iat > now + CLOCK_SKEW_SECONDS) {
    return "The token's iat claim is missing or in the future.";
  }

  const audience = config.expectedAudience ?? requestHostname(req);
  if (claims.aud !== audience) {
    return `The aud claim is ${JSON.stringify(claims.aud)}, not ${JSON.stringify(audience)}.`;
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

export function verifyIdentity(
  req: IncomingMessage,
  config: Config,
  now = nowSeconds(),
): IdentityResult {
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

  const verification = verifyHs256(token, config.jwtSharedSecret);
  if (!verification.ok) {
    return { status: "invalid", reason: verification.reason };
  }
  const problem = checkClaims(verification.claims, req, config, now);
  return problem === undefined
    ? { status: "valid", claims: verification.claims }
    : { status: "invalid", reason: problem };
}

export function identityUser(claims: JwtClaims, config: Config): IdentityUser {
  return {
    email: claims[config.jwtAttributeEmail],
    first_name: claims[config.jwtAttributeFirstName],
    last_name: claims[config.jwtAttributeLastName],
    groups: claims[config.jwtAttributeGroups],
  };
}
