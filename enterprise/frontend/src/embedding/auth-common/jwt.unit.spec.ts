import { setupSsoEndpointError } from "__support__/server-mocks/sso";

import { jwtDefaultRefreshTokenFunction } from "./jwt";

const INSTANCE_URL = "http://localhost:3000";

describe("jwtDefaultRefreshTokenFunction", () => {
  it("should include backend error message when token exchange fails", async () => {
    setupSsoEndpointError({
      status: 402,
      body: {
        message: "Embedding SDK for React is disabled.",
      },
    });

    await expect(
      jwtDefaultRefreshTokenFunction(
        "http://localhost:8080/sso/metabase",
        INSTANCE_URL,
        {},
        async () => ({ jwt: "signed-token" }),
      ),
    ).rejects.toThrow(
      "status: 402, message: Embedding SDK for React is disabled.",
    );
  });
});
