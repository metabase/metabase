import { getAppName, getRedirectDescription } from "./utils";

describe("getAppName", () => {
  it("uses the registered name", () => {
    expect(getAppName("Heron CLI")).toBe("Heron CLI");
  });

  it("falls back when the client gave no name", () => {
    expect(getAppName(null)).toBe("Unnamed app");
  });
});

describe("getRedirectDescription", () => {
  it("describes an app that redirects to the user's device", () => {
    expect(getRedirectDescription({ local_app: true, web_hosts: [] })).toBe(
      "Redirects to an app on your device",
    );
  });

  it("says where an app with only web hosts redirects to", () => {
    expect(
      getRedirectDescription({
        local_app: false,
        web_hosts: ["claude.ai", "heron.example"],
      }),
    ).toBe("Redirects to claude.ai, heron.example");
  });

  it("names both the user's device and the web hosts of an app that redirects to both", () => {
    expect(
      getRedirectDescription({ local_app: true, web_hosts: ["claude.ai"] }),
    ).toBe("Redirects to an app on your device and to claude.ai");
  });

  it("says nothing for an app whose redirects say nowhere", () => {
    expect(
      getRedirectDescription({ local_app: false, web_hosts: [] }),
    ).toBeNull();
  });
});
