import { makeDistortionCallback } from "./distortions";
import type { SandboxBlockedListener } from "./types";

type SetupDistortionOpts = {
  realm?: Window & typeof globalThis;
};

export function setupDistortion({ realm = window }: SetupDistortionOpts = {}) {
  const onBlocked = jest.fn<
    ReturnType<SandboxBlockedListener>,
    Parameters<SandboxBlockedListener>
  >();
  const callback = makeDistortionCallback("sales", realm, [], onBlocked);

  // The membrane types a distortion as `object -> object`.
  const distort = <T extends object>(ref: T) => callback(ref) as T;

  return { distort, onBlocked };
}
