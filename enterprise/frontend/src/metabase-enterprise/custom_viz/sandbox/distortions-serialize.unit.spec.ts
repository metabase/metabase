import { getNextId } from "__support__/utils";

import { makeDistortionCallback } from "./distortions";

const PLUGIN_ID = getNextId();

function setup() {
  const distort = makeDistortionCallback(PLUGIN_ID);
  return {
    // Calls a browser function the way a plugin does, through the sandbox.
    call: <T>(native: object, thisArg: unknown, ...args: unknown[]): T => {
      // the sandbox returns an object, which is callable when it gets a function
      const distorted = distort(native) as (...a: unknown[]) => T;
      return distorted.apply(thisArg, args);
    },
  };
}

describe("custom visualization sandbox blocks serializing the document", () => {
  it("throws when the plugin serializes the document", () => {
    const { call } = setup();
    const serializer = new XMLSerializer();
    expect(() =>
      call(XMLSerializer.prototype.serializeToString, serializer, document),
    ).toThrow("blocked XMLSerializer.serializeToString");
  });

  it("still serializes the plugin's own element", () => {
    const { call } = setup();
    const serializer = new XMLSerializer();
    const element = document.createElement("div");
    element.textContent = "chart";

    const out = call<string>(
      XMLSerializer.prototype.serializeToString,
      serializer,
      element,
    );
    expect(out).toContain("chart");
  });
});
