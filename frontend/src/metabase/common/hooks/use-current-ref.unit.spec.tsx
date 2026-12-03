import { Suspense, startTransition } from "react";

import { act, fireEvent, render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";

import { useCurrentRef } from "./use-current-ref";

it("exposes only the committed value to an existing event handler", () => {
  const pending = defer<void>();
  const onRead = jest.fn<void, [string]>();

  function Content({ label }: { label: string }) {
    const latest = useCurrentRef(label);
    if (label === "pending") {
      throw pending.promise;
    }
    return <button onClick={() => onRead(latest.current)}>Read {label}</button>;
  }

  const renderContent = (label: string) => (
    <Suspense fallback="Loading">
      <Content label={label} />
    </Suspense>
  );

  const { rerender } = render(renderContent("initial"));
  rerender(renderContent("committed"));
  act(() => {
    startTransition(() => rerender(renderContent("pending")));
  });
  fireEvent.click(screen.getByRole("button", { name: "Read committed" }));
  expect(onRead).toHaveBeenCalledTimes(1);
  expect(onRead).toHaveBeenCalledWith("committed");
});
