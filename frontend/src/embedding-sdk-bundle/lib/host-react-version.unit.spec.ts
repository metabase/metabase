import {
  getHostReactMajorVersion,
  getUnsupportedReactVersionMessage,
  isDeprecatedReactVersion,
  isHostReactVersionSupported,
  logUnsupportedReactVersionOnce,
} from "./host-react-version";

// The SDK requires React 19.2, so 19.1.1 stands in for an unsupported host
// throughout. When the minimum moves up, move these versions up with it.
let mockReactVersion: string | undefined;

jest.mock("react", () => ({
  ...jest.requireActual("react"),
  get version() {
    return mockReactVersion;
  },
}));

const UNSUPPORTED_REACT_MESSAGE =
  "The Metabase modular embedding SDK requires React 19.2 or later, but this application is running React 19.1.1. Upgrade your application to React 19.2 or later to display embedded content.";

describe("getHostReactMajorVersion", () => {
  it.each([
    ["18.3.1", 18],
    ["19.0.0", 19],
    ["19.1.0-canary-abc", 19],
  ])("returns the major of %s", (version, major) => {
    mockReactVersion = version;

    expect(getHostReactMajorVersion()).toBe(major);
  });

  it("returns null when the host React version is unknown", () => {
    mockReactVersion = undefined;

    expect(getHostReactMajorVersion()).toBeNull();
  });
});

describe("isHostReactVersionSupported", () => {
  it.each([
    "17.0.2",
    "18.3.1",
    "19.0.0",
    "19.1.0",
    "19.1.1",
    "19.1.0-canary-abc",
    // The React canary that Next.js 15 bundles, which lacks useEffectEvent.
    "19.2.0-canary-0bdb9206-20250818",
    "19.2.0-rc.1",
  ])("does not support React %s", (version) => {
    mockReactVersion = version;

    expect(isHostReactVersionSupported()).toBe(false);
  });

  it.each([
    "19.2.0",
    "19.2.1",
    "19.2.3",
    "19.2.1-canary-abc",
    "19.3.0-canary-abc",
    "19.3.1",
    "19.10.0",
    "20.0.0",
  ])("supports React %s", (version) => {
    mockReactVersion = version;

    expect(isHostReactVersionSupported()).toBe(true);
  });

  it.each([undefined, "", "19", "19.1", "not-a-version"])(
    "treats an unknown host React version (%p) as supported",
    (version) => {
      mockReactVersion = version;

      expect(isHostReactVersionSupported()).toBe(true);
    },
  );
});

describe("isDeprecatedReactVersion", () => {
  it.each([
    "18.3.1",
    "19.0.0",
    "19.1.0",
    "19.1.9",
    "19.1.0-canary-abc",
    "19.2.0-canary-0bdb9206-20250818",
    "19.2.0-rc.1",
  ])("is true for React %s", (version) => {
    expect(isDeprecatedReactVersion(version)).toBe(true);
  });

  it.each([
    "19.2.0",
    "19.2.1",
    "19.2.1-canary-abc",
    "19.3.0-canary-abc",
    "19.10.0",
    "20.0.0",
  ])("is false for React %s", (version) => {
    expect(isDeprecatedReactVersion(version)).toBe(false);
  });

  it.each(["", "19", "19.1", "unknown"])(
    "is false for an unreadable version %j",
    (version) => {
      expect(isDeprecatedReactVersion(version)).toBe(false);
    },
  );
});

describe("getUnsupportedReactVersionMessage", () => {
  it("names the required and the detected React versions", () => {
    mockReactVersion = "19.1.1";

    expect(getUnsupportedReactVersionMessage()).toBe(UNSUPPORTED_REACT_MESSAGE);
  });

  it.each([
    // Next.js 15 and Next.js 14 App Router canaries.
    "19.2.0-canary-0bdb9206-20250818",
    "18.3.0-canary-14898b6a9-20240318",
  ])("adds the Next.js App Router hint for the prerelease %s", (version) => {
    mockReactVersion = version;

    expect(getUnsupportedReactVersionMessage()).toBe(
      `The Metabase modular embedding SDK requires React 19.2 or later, but this application is running React ${version}. Upgrade your application to React 19.2 or later to display embedded content. If it uses the Next.js App Router, upgrade to Next.js 16, because earlier versions bundle their own React canary.`,
    );
  });
});

describe("logUnsupportedReactVersionOnce", () => {
  it("logs the unsupported React message once across calls", () => {
    mockReactVersion = "19.1.1";
    const consoleError = jest
      .spyOn(console, "error")
      .mockImplementation(() => {});

    logUnsupportedReactVersionOnce();
    logUnsupportedReactVersionOnce();

    expect(consoleError).toHaveBeenCalledTimes(1);
    expect(consoleError).toHaveBeenCalledWith(UNSUPPORTED_REACT_MESSAGE);

    consoleError.mockRestore();
  });
});
