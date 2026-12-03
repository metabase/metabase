import { render } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useEffect } from "react";

import { screen } from "__support__/ui";

import { useProgressiveLoader } from "./use-progressive-loader";

function Card({ id, load, onLoaded }: CardProps) {
  useEffect(() => load(id), [id, load]);
  return <button onClick={() => onLoaded(id)}>{id}</button>;
}

type CardProps = {
  id: string;
  load: (id: string) => void;
  onLoaded: (id: string) => void;
};

function CardList({
  items,
  load,
}: {
  items: string[];
  load: CardProps["load"];
}) {
  const [visibleItems, markItemAsReady] = useProgressiveLoader({
    items,
    getItemId: (item) => item,
    chunkSize: 2,
  });

  return visibleItems.map((id) => (
    <Card key={id} id={id} load={load} onLoaded={markItemAsReady} />
  ));
}

it("starts only the first batch of a replacement card list", async () => {
  const load = jest.fn<void, [string]>();
  const { rerender } = render(
    <CardList items={["A", "B", "C", "D"]} load={load} />,
  );
  expect(load.mock.calls).toEqual([["A"], ["B"]]);

  await userEvent.click(screen.getByRole("button", { name: "A" }));
  expect(screen.queryByRole("button", { name: "C" })).not.toBeInTheDocument();
  await userEvent.click(screen.getByRole("button", { name: "B" }));
  expect(load.mock.calls).toEqual([["A"], ["B"], ["C"], ["D"]]);

  load.mockClear();
  rerender(<CardList items={["E", "F", "G", "H"]} load={load} />);
  expect(load.mock.calls).toEqual([["E"], ["F"]]);

  await userEvent.click(screen.getByRole("button", { name: "E" }));
  await userEvent.click(screen.getByRole("button", { name: "F" }));
  expect(load.mock.calls).toEqual([["E"], ["F"], ["G"], ["H"]]);
});
