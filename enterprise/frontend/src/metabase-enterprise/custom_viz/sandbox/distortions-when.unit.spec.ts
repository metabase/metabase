const PLUGIN_ID = 3;

describe("custom visualization sandbox blocks the Observable when() API", () => {
  it("replaces EventTarget.prototype.when with a function that throws", async () => {
    const realWhen = Object.getOwnPropertyDescriptor(
      EventTarget.prototype,
      "when",
    );
    const stubWhen = function when() {
      return { subscribe: () => undefined };
    };
    Object.defineProperty(EventTarget.prototype, "when", {
      value: stubWhen,
      configurable: true,
      writable: true,
    });

    try {
      // the module captures `when` at load, so load it after the stub exists
      jest.resetModules();
      const { makeDistortionCallback } = await import("./distortions");
      const distort = makeDistortionCallback(PLUGIN_ID);

      // the sandbox types a distortion as `object`; it is callable for a function
      const distorted = distort(stubWhen) as () => unknown;
      expect(distorted).not.toBe(stubWhen);
      expect(() => distorted()).toThrow("blocked API call: EventTarget.when");
    } finally {
      if (realWhen) {
        Object.defineProperty(EventTarget.prototype, "when", realWhen);
      } else {
        Reflect.deleteProperty(EventTarget.prototype, "when");
      }
    }
  });
});
