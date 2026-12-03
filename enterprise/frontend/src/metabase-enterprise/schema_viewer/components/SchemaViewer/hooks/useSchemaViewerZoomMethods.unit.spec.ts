import { act, renderHook } from "__support__/ui";

import { useSchemaViewerZoomMethods } from "./useSchemaViewerZoomMethods";

it("cancels a pending viewport animation frame on unmount", () => {
  jest.useFakeTimers();
  try {
    const { result, unmount } = renderHook(() =>
      useSchemaViewerZoomMethods(null),
    );
    const beforeZoom = jest.getTimerCount();

    act(() => result.current.zoomToCanvas());
    expect(jest.getTimerCount()).toBe(beforeZoom + 1);
    unmount();

    expect(jest.getTimerCount()).toBe(beforeZoom);
  } finally {
    jest.useRealTimers();
  }
});
