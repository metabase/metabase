jest.mock("@floating-ui/dom", () => ({
  ...jest.requireActual("@floating-ui/dom"),
  computePosition: jest.fn(),
}));

test("a package partial mock preserves actual exports for its consumers", () => {
  const mocked = require("@floating-ui/dom");
  const actual = jest.requireActual("@floating-ui/dom");

  expect(typeof actual.offset).toBe("function");
  expect(mocked.offset).toBe(actual.offset);
  expect(jest.isMockFunction(mocked.computePosition)).toBe(true);
  expect(jest.isMockFunction(actual.computePosition)).toBe(false);
  expect(jest.requireMock("@floating-ui/dom")).toBe(mocked);
  expect(require("@floating-ui/react").offset(8)).toMatchObject({
    name: "offset",
    options: [8, undefined],
  });
});

test("resetting modules does not discard the partial mock factory", () => {
  const before = require("@floating-ui/dom");
  jest.resetModules();
  const after = require("@floating-ui/dom");

  expect(after.computePosition).not.toBe(before.computePosition);
  expect(jest.isMockFunction(after.computePosition)).toBe(true);
  expect(typeof after.offset).toBe("function");
});
