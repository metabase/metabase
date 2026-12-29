export {};

const PLUGIN_ID = 9;

describe("custom visualization sandbox blocks document.evaluate (XPath)", () => {
  it("replaces Document.prototype.evaluate with a function that throws", async () => {
    const real = Object.getOwnPropertyDescriptor(
      Document.prototype,
      "evaluate",
    );
    const stub = function evaluate() {
      return { stringValue: "" };
    };
    Object.defineProperty(Document.prototype, "evaluate", {
      value: stub,
      configurable: true,
      writable: true,
    });

    try {
      // the module captures `evaluate` at load, so load it after the stub exists
      jest.resetModules();
      const { makeDistortionCallback } = await import("./distortions");
      const distort = makeDistortionCallback(PLUGIN_ID);

      // the sandbox types a distortion as `object`; it is callable for a function
      const distorted = distort(stub) as () => unknown;
      expect(distorted).not.toBe(stub);
      expect(() => distorted()).toThrow("blocked API call: Document.evaluate");
    } finally {
      if (real) {
        Object.defineProperty(Document.prototype, "evaluate", real);
      } else {
        Reflect.deleteProperty(Document.prototype, "evaluate");
      }
    }
  });
});
