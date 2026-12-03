import userEvent from "@testing-library/user-event";
import { KBarProvider, useKBar } from "kbar";
import { Suspense, startTransition, useMemo, useState } from "react";

import { render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";

import type { PaletteActionImpl } from "../types";

import { PaletteResultList } from "./PaletteResultsList";

const ACTIONS = [
  { id: "first", name: "First result" },
  { id: "second", name: "Second result" },
  { id: "third", name: "Third result" },
];

function Results({ suspend }: { suspend: () => never }) {
  const [pending, setPending] = useState(false);
  const { first, second, third } = useKBar((state) => ({
    first: state.actions.first,
    second: state.actions.second,
    third: state.actions.third,
  }));
  const items = useMemo(() => {
    const options = pending ? [first, "Another group", third] : [first, second];
    return options.filter(
      (option): option is PaletteActionImpl | string =>
        typeof option === "string" || option.icon === undefined,
    );
  }, [first, second, third, pending]);

  return (
    <>
      <button onClick={() => startTransition(() => setPending(true))}>
        Change results
      </button>
      <PaletteResultList
        items={items}
        minHeight={0}
        maxHeight={300}
        liveSearchTerm=""
        renderItem={({ item }) => {
          if (pending) {
            suspend();
          }
          return <span>{typeof item === "string" ? item : item.name}</span>;
        }}
      />
    </>
  );
}

it("navigates the visible options while new results have not committed", async () => {
  const { promise } = defer<void>();
  const suspend = jest.fn(() => {
    throw promise;
  });
  render(
    <KBarProvider actions={ACTIONS}>
      <Suspense fallback="Loading results">
        <Results suspend={suspend} />
      </Suspense>
    </KBarProvider>,
  );
  expect(
    screen.getByRole("option", { name: "First result", selected: true }),
  ).toBeInTheDocument();

  await userEvent.click(screen.getByRole("button", { name: "Change results" }));
  expect(suspend).toHaveBeenCalled();
  expect(screen.queryByText("Loading results")).not.toBeInTheDocument();
  await userEvent.keyboard("{ArrowDown}");

  expect(
    screen.getByRole("option", { name: "Second result", selected: true }),
  ).toBeInTheDocument();
});
