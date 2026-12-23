import { fireEvent, render, renderHook, screen } from "@testing-library/react";
import { createPortal } from "react-dom";

import { useClickOrDoubleClick } from "./use-click-or-double-click";

function Chip({ onClick }: { onClick: (() => void) | undefined }) {
  const handleClick = useClickOrDoubleClick(onClick);
  return (
    <div onClick={handleClick}>
      <span>Name</span>
      <button>Remove</button>
      {createPortal(<span>Menu item</span>, document.body)}
    </div>
  );
}

describe("useClickOrDoubleClick", () => {
  beforeEach(() => jest.useFakeTimers());
  afterEach(() => jest.useRealTimers());

  it("calls back after the double-click delay for a mouse click, and at once for a keyboard click", () => {
    const onClick = jest.fn<void, []>();
    render(<Chip onClick={onClick} />);

    fireEvent.click(screen.getByText("Name"), { detail: 1 });
    jest.advanceTimersByTime(199);
    expect(onClick).not.toHaveBeenCalled();
    jest.advanceTimersByTime(1);
    expect(onClick).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByText("Name"), { detail: 0 });
    expect(onClick).toHaveBeenCalledTimes(2);
  });

  it("doesn't call back for a double-click or a click from a portal", () => {
    const onClick = jest.fn<void, []>();
    render(<Chip onClick={onClick} />);

    fireEvent.click(screen.getByText("Name"), { detail: 1 });
    fireEvent.click(screen.getByText("Name"), { detail: 2 });
    fireEvent.click(screen.getByText("Menu item"), { detail: 1 });
    jest.advanceTimersByTime(300);

    expect(onClick).not.toHaveBeenCalled();
  });

  it.each([
    [
      "a control inside the element is clicked",
      () => fireEvent.click(screen.getByRole("button")),
    ],
    [
      "the callback goes away",
      (view: ReturnType<typeof render>) =>
        view.rerender(<Chip onClick={undefined} />),
    ],
    [
      "the element unmounts",
      (view: ReturnType<typeof render>) => view.unmount(),
    ],
  ])("cancels a pending call when %s", (_, cancel) => {
    const onClick = jest.fn<void, []>();
    const view = render(<Chip onClick={onClick} />);

    fireEvent.click(screen.getByText("Name"), { detail: 1 });
    cancel(view);
    jest.advanceTimersByTime(300);

    expect(onClick).not.toHaveBeenCalled();
  });

  it("gives no handler without a callback", () => {
    const { result } = renderHook(() => useClickOrDoubleClick(undefined));
    expect(result.current).toBeUndefined();
  });
});
