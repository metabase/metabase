import {
  type ReactNode,
  createContext,
  useContext,
  useLayoutEffect,
  useState,
} from "react";

import type { SdkComponentName } from "embedding-sdk-bundle/analytics/component-events";

import { SdkComponentPerformance } from "./event";

const SdkComponentPerformanceContext =
  createContext<SdkComponentPerformance | null>(null);

/** The time the `ComponentProvider` around the component first rendered */
export const SdkProviderRenderTimeContext = createContext<number | undefined>(
  undefined,
);

/** Measures the public component inside it. Only the first one that mounts can send the event. */
export function SdkComponentPerformanceBoundary({
  sdkComponentName,
  children,
}: {
  sdkComponentName: SdkComponentName;
  children: ReactNode;
}) {
  const providerRenderTimeMs = useContext(SdkProviderRenderTimeContext);
  const [componentPerformance] = useState(() => {
    const newComponentPerformance = new SdkComponentPerformance(
      sdkComponentName,
    );
    if (providerRenderTimeMs !== undefined) {
      newComponentPerformance.recordMark(
        "first_component_provider_render",
        providerRenderTimeMs,
      );
    }
    return newComponentPerformance;
  });

  useLayoutEffect(() => {
    componentPerformance.mount();
    return () => componentPerformance.unmount();
  }, [componentPerformance]);

  return (
    <SdkComponentPerformanceContext.Provider value={componentPerformance}>
      {children}
    </SdkComponentPerformanceContext.Provider>
  );
}

/** Records `first_component_render` at its first render. */
export function SdkComponentPerformanceFirstRender({
  children,
}: {
  children: ReactNode;
}) {
  // Not in an effect: the effects of the children run first, and they start the requests
  useSdkComponentPerformance()?.recordMark("first_component_render");

  return children;
}

export function useSdkComponentPerformance(): SdkComponentPerformance | null {
  return useContext(SdkComponentPerformanceContext);
}
