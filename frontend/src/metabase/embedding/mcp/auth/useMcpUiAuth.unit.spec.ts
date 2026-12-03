import { App } from "@modelcontextprotocol/ext-apps";
import { act, renderHook } from "@testing-library/react";

import { defer } from "metabase/utils/promise";

import { installMcpUiCredential, refreshMcpUiAuth } from "./mcpUiAuth";
import { useMcpUiAuth } from "./useMcpUiAuth";

jest.mock("./mcpUiAuth");

describe("useMcpUiAuth", () => {
  it("does not publish auth if the refresh effect is disposed before the result is applied", async () => {
    jest.useFakeTimers();
    const app = new App({ name: "Test app", version: "1.0.0" });
    jest.spyOn(app, "getHostCapabilities").mockReturnValue({ serverTools: {} });
    const pending = defer<Awaited<ReturnType<typeof refreshMcpUiAuth>>>();
    jest.mocked(refreshMcpUiAuth).mockReturnValue(pending.promise);
    const onAuthenticated = jest.fn((): void => undefined);

    try {
      const { unmount } = renderHook(() =>
        useMcpUiAuth({ app, refreshKey: 1, onAuthenticated }),
      );

      await act(async () => {
        pending.resolve({
          auth: { credential: "stale-credential", sessionId: "stale-session" },
          expiresAt: Date.now() + 10_000,
        });
        unmount();
      });

      expect(onAuthenticated).not.toHaveBeenCalled();
      expect(installMcpUiCredential).not.toHaveBeenCalled();
    } finally {
      jest.useRealTimers();
    }
  });
});
