import type { CustomVizPluginId } from "metabase-types/api";

/**
 * Asserts the sandbox blocks a browser API that `distortions.ts` captures at
 * module load (such as `document.evaluate` or `EventTarget.prototype.when`).
 * The module reads the reference once at import, so the test installs a stub
 * on the prototype, re-imports so the module captures the stub, checks the
 * plugin gets a throwing stand-in, then restores the global.
 */
export async function expectBlockedCapturedApi({
  target,
  name,
  pluginId,
  message,
}: {
  target: object;
  name: string;
  pluginId: CustomVizPluginId;
  message: string;
}) {
  const real = Object.getOwnPropertyDescriptor(target, name);
  const stub = function stub() {
    return {};
  };
  Object.defineProperty(target, name, {
    value: stub,
    configurable: true,
    writable: true,
  });

  try {
    jest.resetModules();
    const { makeDistortionCallback } = await import("./distortions");
    const distort = makeDistortionCallback(pluginId);

    // the sandbox types a distortion as `object`; it is callable for a function
    const distorted = distort(stub) as () => unknown;
    expect(distorted).not.toBe(stub);
    expect(() => distorted()).toThrow(message);
  } finally {
    if (real) {
      Object.defineProperty(target, name, real);
    } else {
      Reflect.deleteProperty(target, name);
    }
  }
}
