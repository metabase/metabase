import userEvent from "@testing-library/user-event";

import { act, mockGetBoundingClientRect, render, screen } from "__support__/ui";
import resizeObserver from "metabase/utils/resize-observer";

import { EllipsifiedPath } from "./EllipsifiedPath";

it("shows the full path when a replacement crumb is truncated", async () => {
  jest.useFakeTimers();
  try {
    mockGetBoundingClientRect({ width: 120, height: 20 });
    const observer = new ResizeObserver(() => {});
    jest
      .spyOn(resizeObserver, "subscribe")
      .mockImplementation((target, callback) => {
        callback(
          {
            target,
            contentRect: target.getBoundingClientRect(),
            contentBoxSize: [],
            borderBoxSize: [],
            devicePixelContentBoxSize: [],
          },
          observer,
        );
      });
    const createRange = document.createRange.bind(document);
    jest.spyOn(document, "createRange").mockImplementation(() => {
      const range = createRange();
      range.getBoundingClientRect = () =>
        new DOMRect(
          0,
          0,
          range.startContainer.textContent?.includes("Long") ? 300 : 25,
          20,
        );
      return range;
    });
    const user = userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
    const { rerender } = render(
      <EllipsifiedPath items={["Short"]} tooltip="Short" />,
    );
    act(() => jest.advanceTimersByTime(200));
    await user.hover(screen.getByText("Short"));
    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();

    rerender(
      <EllipsifiedPath
        items={["Long replacement"]}
        tooltip="Full path / Long replacement"
      />,
    );
    act(() => jest.advanceTimersByTime(200));
    await user.hover(screen.getByText("Long replacement"));
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Full path / Long replacement",
    );
  } finally {
    jest.restoreAllMocks();
    jest.useRealTimers();
  }
});
