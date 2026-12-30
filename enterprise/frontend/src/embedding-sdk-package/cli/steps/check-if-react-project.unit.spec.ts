import { isReactVersionSupported } from "./check-if-react-project";

describe("isReactVersionSupported", () => {
  it.each([
    "19.2.0",
    "19.2.1-canary-abc",
    "19.3.0-canary-abc",
    "19.3.1",
    "^19.2.0",
    "~19.3.0",
    "^19.2",
  ])("accepts %s", (version) => {
    expect(isReactVersionSupported(version)).toBe(true);
  });

  it.each([
    "18.3.1",
    "19.1.1",
    "^19.0.0",
    "^19",
    // The React canary that Next.js 15 bundles, which lacks useEffectEvent.
    "19.2.0-canary-0bdb9206-20250818",
    "19.2.0-rc.1",
    "20.0.0",
    "latest",
  ])("rejects %s", (version) => {
    expect(isReactVersionSupported(version)).toBe(false);
  });
});
