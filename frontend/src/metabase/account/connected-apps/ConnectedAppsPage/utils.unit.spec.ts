import { getAppName, getRedirectTargets } from "./utils";

describe("getAppName", () => {
  it("uses the registered name", () => {
    expect(getAppName("Heron CLI")).toBe("Heron CLI");
  });

  it("falls back when the client gave no name", () => {
    expect(getAppName(null)).toBe("Unnamed app");
  });
});

describe("getRedirectTargets", () => {
  it("names the user's device for an app that redirects there", () => {
    expect(getRedirectTargets({ local_app: true, web_hosts: [] })).toBe(
      "An app on your device",
    );
  });

  it("lists the web hosts of an app with only web hosts", () => {
    expect(
      getRedirectTargets({
        local_app: false,
        web_hosts: ["claude.ai", "heron.example"],
      }),
    ).toBe("claude.ai, heron.example");
  });

  it("names the user's device first, then the web hosts, for an app that redirects to both", () => {
    expect(
      getRedirectTargets({ local_app: true, web_hosts: ["claude.ai"] }),
    ).toBe("An app on your device, claude.ai");
  });

  it("says nothing for an app whose redirects say nowhere", () => {
    expect(getRedirectTargets({ local_app: false, web_hosts: [] })).toBeNull();
  });
});
