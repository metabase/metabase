import { randomUUID } from "node:crypto";

import { type Config, DEFAULT_CONFIG } from "../src/config.ts";
import { TOKEN_USE, TOKEN_USE_CLAIM } from "../src/identity.ts";
import { type JwtClaims, signHs256 } from "../src/jwt.ts";
import { type RunningServer, startServer } from "../src/server.ts";

export const TEST_CONFIG: Config = { ...DEFAULT_CONFIG, port: 0 };

export const startTestServer = (): Promise<RunningServer> =>
  startServer(TEST_CONFIG);

export const crmHeaders = (
  extra: Record<string, string> = {},
): Record<string, string> => ({
  authorization: `Bearer ${TEST_CONFIG.crmApiToken}`,
  "content-type": "application/json",
  ...extra,
});

export function identityToken(
  baseUrl: string,
  method: string,
  path: string,
  overrides: JwtClaims = {},
  secret = TEST_CONFIG.jwtSharedSecret,
): string {
  const url = new URL(path, baseUrl);
  const now = Math.floor(Date.now() / 1000);
  return signHs256(
    {
      email: "jane@acme.com",
      first_name: "Jane",
      last_name: "Doe",
      groups: ["Finance", "All Users"],
      iss: "http://metabase.test",
      aud: url.hostname,
      htm: method,
      htu: url.href,
      app: "sales-desk",
      action: "vC72E5J6kRLVrxUWYLTlp",
      jti: randomUUID(),
      iat: now,
      exp: now + 60,
      [TOKEN_USE_CLAIM]: TOKEN_USE,
      ...overrides,
    },
    secret,
  );
}
