import { act, renderHook } from "@testing-library/react";

import { useAutoScrollIntoView } from "./use-auto-scroll-into-view";

interface SetupOpts {
  enabled?: boolean;
}

function setup({ enabled = true }: SetupOpts = {}) {
  const scrollIntoView = jest.fn<
    void,
    Parameters<HTMLElement["scrollIntoView"]>
  >();
  const ref = {
    current: Object.assign(document.createElement("div"), { scrollIntoView }),
  };
  const onScrolled = jest.fn((): void => undefined);
  const { rerender, unmount } = renderHook(
    (props: { enabled: boolean }) =>
      useAutoScrollIntoView({ ref, onScrolled, ...props }),
    { initialProps: { enabled } },
  );

  const runFrames = (count: number) =>
    act(() => {
      for (let index = 0; index < count; index++) {
        jest.advanceTimersToNextFrame();
      }
    });

  const setEnabled = (nextEnabled: boolean) =>
    rerender({ enabled: nextEnabled });

  return { scrollIntoView, onScrolled, runFrames, setEnabled, unmount };
}

describe("useAutoScrollIntoView", () => {
  beforeEach(() => {
    jest.useFakeTimers();
  });

  afterEach(() => {
    jest.useRealTimers();
  });

  it("does nothing when it is not the target dashcard", () => {
    const { scrollIntoView, onScrolled, runFrames } = setup({ enabled: false });

    runFrames(5);

    expect(scrollIntoView).not.toHaveBeenCalled();
    expect(onScrolled).not.toHaveBeenCalled();
  });

  it("scrolls and reports right away, without waiting for a frame", () => {
    const { scrollIntoView, onScrolled } = setup();

    expect(scrollIntoView).toHaveBeenCalledTimes(1);
    expect(onScrolled).toHaveBeenCalledTimes(1);
  });

  it("scrolls when an already mounted card becomes the target", () => {
    const { scrollIntoView, onScrolled, setEnabled } = setup({
      enabled: false,
    });

    setEnabled(true);

    expect(scrollIntoView).toHaveBeenCalledTimes(1);
    expect(onScrolled).toHaveBeenCalledTimes(1);
  });

  it("keeps correcting the scroll while the grid lays itself out, then stops", () => {
    const { scrollIntoView, setEnabled, runFrames } = setup();

    // Reporting the scroll clears the hash, which is what turns `enabled` off.
    setEnabled(false);

    runFrames(30);

    expect(scrollIntoView).toHaveBeenCalledTimes(20);
  });

  it("runs only one correction per frame when the same card is targeted again", () => {
    const { scrollIntoView, onScrolled, setEnabled, runFrames } = setup();

    setEnabled(false);
    setEnabled(true);
    expect(scrollIntoView).toHaveBeenCalledTimes(2);
    expect(onScrolled).toHaveBeenCalledTimes(2);

    runFrames(1);
    expect(scrollIntoView).toHaveBeenCalledTimes(3);
  });

  it("stops correcting after unmount even if the card was targeted again", () => {
    const { scrollIntoView, setEnabled, runFrames, unmount } = setup();

    setEnabled(false);
    setEnabled(true);
    unmount();
    runFrames(3);

    expect(scrollIntoView).toHaveBeenCalledTimes(2);
  });
});
