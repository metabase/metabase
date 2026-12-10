import { monitorOAuthClientDetail } from "./monitor";

describe("monitorOAuthClientDetail", () => {
  it("keeps the client id in one path segment", () => {
    expect(monitorOAuthClientDetail("../../user")).toBe(
      "/monitor/oauth-clients/..%2F..%2Fuser",
    );
  });
});
