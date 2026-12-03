import { Suspense, startTransition } from "react";

import { act, render, screen, waitFor } from "__support__/ui";
import {
  resetMockExplicitSize,
  setMockExplicitSize,
} from "metabase/common/components/ExplicitSize/tests/mock-size";
import { defer } from "metabase/utils/promise";

import { DebouncedFrame } from "./DebouncedFrame";

it("only fades and disables the frame for committed size changes", async () => {
  const pending = defer<void>();

  function PendingContent({ shouldSuspend }: { shouldSuspend: boolean }) {
    if (shouldSuspend) {
      throw pending.promise;
    }
    return <button>Open chart</button>;
  }

  const renderFrame = (shouldSuspend: boolean) => (
    <Suspense fallback="Loading">
      <DebouncedFrame>
        <PendingContent shouldSuspend={shouldSuspend} />
      </DebouncedFrame>
    </Suspense>
  );

  try {
    setMockExplicitSize({ width: 400, height: 300 });
    const { rerender } = render(renderFrame(false));
    const frame = screen.getByTestId("debounced-frame-root");
    expect(screen.getByRole("button", { name: "Open chart" })).toBeVisible();

    setMockExplicitSize({ width: 450, height: 300 });
    act(() => {
      startTransition(() => rerender(renderFrame(true)));
    });
    expect(frame).not.toHaveStyle("pointer-events: none");
    expect(frame).not.toHaveStyle("opacity: 0.5");

    setMockExplicitSize({ width: 500, height: 300 });
    rerender(renderFrame(false));
    expect(frame).toHaveStyle("pointer-events: none; opacity: 0.5");
    await waitFor(() => {
      expect(frame).not.toHaveStyle("pointer-events: none");
      expect(frame).not.toHaveStyle("opacity: 0.5");
    });
  } finally {
    resetMockExplicitSize();
  }
});
