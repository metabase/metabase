import {
  getHostReactVersion,
  isDeprecatedReactVersion,
} from "./host-react-version";

let mockReactVersion: string | undefined;

jest.mock("react", () => ({
  ...jest.requireActual("react"),
  get version() {
    return mockReactVersion;
  },
}));

describe("getHostReactVersion", () => {
  it("returns the host React version", () => {
    mockReactVersion = "19.1.0";

    expect(getHostReactVersion()).toBe("19.1.0");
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
