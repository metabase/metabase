type RtkEndpointAction<Result> = {
  unwrap: () => Promise<Result>;
  abort?: () => void;
  unsubscribe?: () => void;
};

type RtkEndpointThunk<Result> = (
  dispatch: never,
  getState: never,
  extraArgument: never,
) => RtkEndpointAction<Result>;

/**
 * Structural minimum of an RTK Query endpoint descriptor. Concrete endpoints from
 * RTK Query carry many extra properties (hooks, selectors, etc.) — we only rely
 * on `initiate` here, and read the request and result types from it.
 */
type RtkEndpoint<Request, Result> = {
  initiate: (
    request: Request,
    // `track` is a mutation option. TypeScript rejects mutation endpoints
    // unless the options share a property with theirs.
    options: { forceRefetch?: boolean; track?: boolean },
  ) => RtkEndpointThunk<Result>;
};

type RtkDispatch = (thunk: never) => unknown;

type RunRtkEndpointOptions = {
  forceRefetch?: boolean;
  /**
   * Abort the in-flight request when this signal fires. Lets callers tie an
   * imperative dispatch into an external `AbortController` (e.g. cancelling a
   * stale fetch when the user navigates away), mirroring the `signal` option
   * the legacy API clients accept.
   */
  signal?: AbortSignal;
};

/**
 * Imperatively dispatch an RTK Query endpoint, await its result, and clean up
 * the subscription. Use this when you need an endpoint's data inside a thunk
 * or other non-component code path, where the `useFooQuery` hook isn't an
 * option.
 *
 * Pass a `signal` to cancel the in-flight request: it's wired to RTK Query's
 * `.abort()`, so aborts surface as the standard `DOMException` AbortError and
 * callers can `isAbortError`-check them.
 */
export async function runRtkEndpoint<Request, Result>(
  request: NoInfer<Request>,
  dispatch: RtkDispatch,
  endpoint: RtkEndpoint<Request, Result>,
  { forceRefetch = true, signal }: RunRtkEndpointOptions = {},
): Promise<Result> {
  const thunk = endpoint.initiate(request, { forceRefetch });
  // Callers pass dispatches bound to different states, which no single dispatch
  // type covers. Dispatching a thunk returns what the thunk returns.
  const action = dispatch(thunk as never) as RtkEndpointAction<Result>;

  const abort = () => action.abort?.();
  if (signal?.aborted) {
    abort();
  }
  signal?.addEventListener("abort", abort);

  try {
    return await action.unwrap();
  } finally {
    signal?.removeEventListener("abort", abort);
    action.unsubscribe?.();
  }
}
