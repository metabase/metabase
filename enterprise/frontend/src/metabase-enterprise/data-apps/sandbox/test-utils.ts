import { makeDistortionCallback } from "./distortions";
import type { SandboxBlockedListener } from "./types";

type SetupDistortionOpts = {
  realm?: Window & typeof globalThis;
};

/**
 * Builds the data-app distortion callback for an app named "sales", and
 * returns `distort`, which applies it to a native ref, and the `onBlocked` mock
 * it reports to.
 */
export function setupDistortion({ realm = window }: SetupDistortionOpts = {}) {
  const onBlocked = jest.fn<
    ReturnType<SandboxBlockedListener>,
    Parameters<SandboxBlockedListener>
  >();
  const callback = makeDistortionCallback("sales", realm, [], onBlocked);

  // The membrane types a distortion as `object -> object`, erasing the call
  // signature of the native ref it replaces, so restore it to invoke it.
  const distort = <T extends object>(ref: T) => callback(ref) as T;

  return { distort, onBlocked };
}
