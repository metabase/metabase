import type * as React from "react";

type ReactModule = typeof React;

type ActivityElementType = ReactModule["Activity"] | symbol;

export type HostReact = Omit<ReactModule, "useEffectEvent" | "Activity"> & {
  useEffectEvent?: ReactModule["useEffectEvent"];
  Activity?: ActivityElementType;
};

export type PolyfilledHostReact = Omit<ReactModule, "Activity"> & {
  Activity: ActivityElementType;
};

type EffectEventCallback = (...args: unknown[]) => unknown;

function throwDuringRender(): never {
  throw new Error(
    "A function wrapped in useEffectEvent can't be called during rendering.",
  );
}

function createUseEffectEvent(react: HostReact): ReactModule["useEffectEvent"] {
  function useEffectEvent(callback: EffectEventCallback): EffectEventCallback {
    const callbackRef = react.useRef<EffectEventCallback>(throwDuringRender);

    // Not a layout effect: libraries call effect events from their own layout effects.
    react.useInsertionEffect(() => {
      callbackRef.current = callback;
    });

    return react.useCallback(
      (...args: unknown[]) => callbackRef.current(...args),
      [],
    );
  }

  // The returned function passes its arguments and result through, so it has the callback's signature.
  return useEffectEvent as ReactModule["useEffectEvent"];
}

function getActivityElementType(reactVersion: string): symbol {
  // react-dom 19.0 and 19.1 already render Activity under these element types; only the `react` export is missing.
  return Symbol.for(
    reactVersion.startsWith("19.0.") ? "react.offscreen" : "react.activity",
  );
}

export function withReactPolyfills(react: HostReact): PolyfilledHostReact {
  return {
    ...react,
    useEffectEvent: react.useEffectEvent ?? createUseEffectEvent(react),
    Activity: react.Activity ?? getActivityElementType(react.version),
  };
}

if (typeof window !== "undefined" && window.METABASE_REACT) {
  window.METABASE_REACT = withReactPolyfills(window.METABASE_REACT);
}
