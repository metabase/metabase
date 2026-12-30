import {
  type ComponentType,
  type LazyExoticComponent,
  lazy,
  useCallback,
  useState,
} from "react";

type RetryableLazy<P extends object> = {
  /** The lazy component. Render it in `Suspense`, inside an error boundary. */
  Component: LazyExoticComponent<ComponentType<P>>;
  /** Changes on each retry. Use it as the `key` of the error boundary. */
  attempt: number;
  /** Loads the component again, after a failed load or render. */
  retry: () => void;
};

/**
 * A lazy component that can load again after its chunk failed to load.
 *
 * `React.lazy` remembers a rejected import and re-throws it on every later
 * render, so a component that failed to fetch can never recover. `retry`
 * makes a new lazy component, and the new `attempt` resets the boundary.
 *
 * `load` must be stable, for example a function at module level.
 */
export function useRetryableLazy<P extends object>(
  load: () => Promise<{ default: ComponentType<P> }>,
): RetryableLazy<P> {
  const [state, setState] = useState(() => ({
    attempt: 0,
    Component: lazy(load),
  }));

  const retry = useCallback(() => {
    setState(({ attempt }) => ({
      attempt: attempt + 1,
      Component: lazy(load),
    }));
  }, [load]);

  return { ...state, retry };
}
