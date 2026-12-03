import { Suspense, startTransition } from "react";

import { act, render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";

import { useUnmountLayout } from "./use-unmount-layout";

it("cleans up the last committed value when an update suspends", () => {
  const pending = defer<void>();
  const cleanup = jest.fn<void, [string]>();

  function Content({ label }: { label: string }) {
    useUnmountLayout(() => cleanup(label));
    if (label === "pending") {
      throw pending.promise;
    }
    return <p>{label}</p>;
  }

  const renderContent = (label: string) => (
    <Suspense fallback="Loading">
      <Content label={label} />
    </Suspense>
  );

  const { rerender, unmount } = render(renderContent("initial"));
  rerender(renderContent("committed"));
  act(() => {
    startTransition(() => rerender(renderContent("pending")));
  });
  expect(screen.getByText("committed")).toBeVisible();
  expect(cleanup).not.toHaveBeenCalled();

  unmount();
  expect(cleanup).toHaveBeenCalledTimes(1);
  expect(cleanup).toHaveBeenCalledWith("committed");
});
