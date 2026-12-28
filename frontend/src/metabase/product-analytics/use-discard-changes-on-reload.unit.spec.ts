import { act, renderHook } from "@testing-library/react";

import type { Card } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";

import { useDiscardChangesOnReload } from "./use-discard-changes-on-reload";

const CARD = createMockCard({ id: 7, name: "Before" });
const RELOADED_CARD = createMockCard({ id: 7, name: "After" });

type HookProps = {
  card: Card | undefined;
};

const setup = () => {
  const onDiscardChanges = jest.fn<void, []>();
  const { result, rerender } = renderHook(
    ({ card }: HookProps) => useDiscardChangesOnReload(card, onDiscardChanges),
    { initialProps: { card: CARD } },
  );
  return { result, rerender, onDiscardChanges };
};

describe("useDiscardChangesOnReload", () => {
  it("keeps the changes until the reloaded card arrives", () => {
    const { result, rerender, onDiscardChanges } = setup();

    act(() => result.current());
    expect(onDiscardChanges).not.toHaveBeenCalled();

    rerender({ card: RELOADED_CARD });
    expect(onDiscardChanges).toHaveBeenCalledTimes(1);
  });

  it("discards the changes at once when the card was reloaded already", () => {
    const { result, rerender, onDiscardChanges } = setup();
    const onCardReplaced = result.current;

    rerender({ card: RELOADED_CARD });
    expect(onDiscardChanges).not.toHaveBeenCalled();

    act(() => onCardReplaced());
    expect(onDiscardChanges).toHaveBeenCalledTimes(1);
  });

  it("discards the changes once for each replaced card", () => {
    const { result, rerender, onDiscardChanges } = setup();
    act(() => result.current());
    rerender({ card: RELOADED_CARD });

    rerender({ card: createMockCard({ id: 7, name: "Renamed later" }) });

    expect(onDiscardChanges).toHaveBeenCalledTimes(1);
  });
});
