import {
  getHostReactMajorVersion,
  getUnsupportedReactVersionMessage,
  isDeprecatedReactVersion,
  isHostReactVersionSupported,
  logUnsupportedReactVersionOnce,
} from "./host-react-version";

// MINIMUM_SUPPORTED_REACT_MAJOR_VERSION is 18, so React 17 stands in for an
// unsupported host throughout. When it moves to 19, move these versions up by one.
let mockReactVersion: string | undefined;

jest.mock("react", () => ({
  ...jest.requireActual("react"),
  get version() {
    return mockReactVersion;
  },
}));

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
  it("does not support React 17", () => {
    mockReactVersion = "17.0.2";

    expect(isHostReactVersionSupported()).toBe(false);
  });

  it("supports React 18", () => {
    mockReactVersion = "18.3.1";

    expect(isHostReactVersionSupported()).toBe(true);
  });

  it("supports React 19", () => {
    mockReactVersion = "19.0.0";

    expect(isHostReactVersionSupported()).toBe(true);
  });

  it("treats an unknown host React version as supported", () => {
    mockReactVersion = undefined;

    expect(isHostReactVersionSupported()).toBe(true);
  });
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
  it("names the required and the detected React major versions", () => {
    mockReactVersion = "17.0.2";

    expect(getUnsupportedReactVersionMessage()).toBe(
      "The Metabase modular embedding SDK requires React 18 or newer, but this application is running React 17. Upgrade your application to React 18 to display embedded content.",
    );
  });
});

describe("logUnsupportedReactVersionOnce", () => {
  it("logs the unsupported React message once across calls", () => {
    mockReactVersion = "17.0.2";
    const consoleError = jest
      .spyOn(console, "error")
      .mockImplementation(() => {});

    logUnsupportedReactVersionOnce();
    logUnsupportedReactVersionOnce();

    expect(consoleError).toHaveBeenCalledTimes(1);
    expect(consoleError).toHaveBeenCalledWith(
      "The Metabase modular embedding SDK requires React 18 or newer, but this application is running React 17. Upgrade your application to React 18 to display embedded content.",
    );

    consoleError.mockRestore();
  });
});
