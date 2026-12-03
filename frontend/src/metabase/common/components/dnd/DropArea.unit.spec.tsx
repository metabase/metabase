import { Suspense, startTransition } from "react";

import { act, render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";

import { DropArea } from "./DropArea";

describe("DropArea", () => {
  it("does not reveal a drop area for a drag update that has not committed", () => {
    jest.useFakeTimers();
    try {
      const pending = defer<void>();
      function PendingDragUpdate({ pendingDrag }: { pendingDrag: boolean }) {
        if (pendingDrag) {
          throw pending.promise;
        }
        return null;
      }

      const renderDrag = (highlighted: boolean, pendingDrag = false) => (
        <Suspense fallback="Loading">
          <DropArea
            connectDropTarget={(element) => element}
            hideUntilDrag
            highlighted={highlighted}
            hovered={false}
            margin={0}
            marginLeft={0}
            marginRight={0}
            marginTop={0}
            marginBottom={0}
          >
            Drop here
          </DropArea>
          <PendingDragUpdate pendingDrag={pendingDrag} />
        </Suspense>
      );

      const { rerender } = render(renderDrag(false));
      expect(screen.queryByText("Drop here")).not.toBeInTheDocument();
      act(() => {
        startTransition(() => rerender(renderDrag(true, true)));
      });
      act(() => jest.runOnlyPendingTimers());
      expect(screen.queryByText("Drop here")).not.toBeInTheDocument();

      rerender(renderDrag(true));
      expect(screen.queryByText("Drop here")).not.toBeInTheDocument();
      act(() => jest.runOnlyPendingTimers());
      expect(screen.getByText("Drop here")).toBeVisible();
    } finally {
      jest.useRealTimers();
    }
  });
});
