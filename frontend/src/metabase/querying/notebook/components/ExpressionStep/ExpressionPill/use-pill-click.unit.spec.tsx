import { fireEvent, render, screen } from "@testing-library/react";

import { usePillClick } from "./use-pill-click";

function Pill({ onOpen }: { onOpen: (() => void) | undefined }) {
  const handleClick = usePillClick(onOpen);
  return (
    <div onClick={handleClick}>
      <span>Name</span>
      <button>Remove</button>
    </div>
  );
}

describe("usePillClick", () => {
  beforeEach(() => jest.useFakeTimers());
  afterEach(() => jest.useRealTimers());

  it.each([
    [
      "a control inside the pill is clicked",
      () => fireEvent.click(screen.getByRole("button")),
    ],
    [
      "the pill can't open anymore",
      (view: ReturnType<typeof render>) =>
        view.rerender(<Pill onOpen={undefined} />),
    ],
    ["the pill unmounts", (view: ReturnType<typeof render>) => view.unmount()],
  ])("cancels a pending open when %s", (_, cancel) => {
    const onOpen = jest.fn();
    const view = render(<Pill onOpen={onOpen} />);

    fireEvent.click(screen.getByText("Name"), { detail: 1 });
    cancel(view);
    jest.advanceTimersByTime(300);

    expect(onOpen).not.toHaveBeenCalled();
  });
});
