test("a following file receives the unmocked package and consumer", () => {
  const dom = require("@floating-ui/dom");
  expect(jest.isMockFunction(dom.computePosition)).toBe(false);
  expect(typeof dom.offset).toBe("function");
  expect(require("@floating-ui/react").offset(8)).toMatchObject({
    name: "offset",
    options: [8, undefined],
  });
});
