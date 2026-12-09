import { act, renderHook } from "@testing-library/react";

import { observeLinkForPrefetch } from "./prefetch";
import { usePrefetchOnVisible } from "./use-prefetch-on-visible";

jest.mock("./prefetch", () => ({
  observeLinkForPrefetch: jest.fn(),
}));

type SetupOpts = {
  path: string | null;
};

function setup({ path }: SetupOpts) {
  const stopObserving = jest.fn<void, []>();
  jest.mocked(observeLinkForPrefetch).mockReturnValue(stopObserving);

  const hookCall = jest.fn<void, []>();
  const { result, rerender } = renderHook(
    (props: SetupOpts) => {
      hookCall();
      return usePrefetchOnVisible(props.path);
    },
    { initialProps: { path } },
  );

  return { result, rerender, stopObserving, hookCall };
}

describe("usePrefetchOnVisible", () => {
  beforeEach(() => {
    jest.mocked(observeLinkForPrefetch).mockReset();
  });

  // react-router's `Link` passes a new merged ref on every render, so the
  // callback is called with null and then the node each time.
  it("does not re-render when the ref callback is called again", () => {
    const { result, stopObserving, hookCall } = setup({ path: "/a" });
    const element = document.createElement("a");
    hookCall.mockClear();

    act(() => {
      for (let i = 0; i < 3; i++) {
        result.current(null);
        result.current(element);
      }
    });

    expect(hookCall).not.toHaveBeenCalled();
    expect(observeLinkForPrefetch).toHaveBeenCalledTimes(3);
    expect(stopObserving).toHaveBeenCalledTimes(2);
  });

  it("stops observing when the element is removed", () => {
    const { result, stopObserving } = setup({ path: "/a" });
    const element = document.createElement("a");

    act(() => result.current(element));
    expect(observeLinkForPrefetch).toHaveBeenCalledWith(element, "/a");
    expect(stopObserving).not.toHaveBeenCalled();

    act(() => result.current(null));
    expect(stopObserving).toHaveBeenCalledTimes(1);
  });

  it("observes the new path when it changes", () => {
    const { result, rerender, stopObserving } = setup({ path: "/a" });
    const element = document.createElement("a");
    const oldRef = result.current;
    act(() => oldRef(element));
    expect(observeLinkForPrefetch).toHaveBeenLastCalledWith(element, "/a");

    rerender({ path: "/b" });
    act(() => {
      oldRef(null);
      result.current(element);
    });

    expect(stopObserving).toHaveBeenCalledTimes(1);
    expect(observeLinkForPrefetch).toHaveBeenCalledTimes(2);
    expect(observeLinkForPrefetch).toHaveBeenLastCalledWith(element, "/b");
  });

  it("stops observing when the path becomes null", () => {
    const { result, rerender, stopObserving } = setup({ path: "/a" });
    const element = document.createElement("a");
    const oldRef = result.current;
    act(() => oldRef(element));

    rerender({ path: null });
    act(() => {
      oldRef(null);
      result.current(element);
    });

    expect(stopObserving).toHaveBeenCalledTimes(1);
    expect(observeLinkForPrefetch).toHaveBeenCalledTimes(1);
  });

  it("does not observe a link with no target", () => {
    const { result } = setup({ path: null });

    act(() => result.current(document.createElement("a")));

    expect(observeLinkForPrefetch).not.toHaveBeenCalled();
  });
});
