import { fireEvent, renderWithProviders, screen } from "__support__/ui";

import { HarmonyWheel } from "./HarmonyWheel";

it("stops changing the brand if the wheel unmounts mid-drag", () => {
  const onBrandChange = jest.fn<void, [string]>();
  const { unmount } = renderWithProviders(
    <HarmonyWheel brand="#ff0000" onBrandChange={onBrandChange} />,
  );
  const dragLayer = screen.getByTestId("harmony-wheel-drag-layer");

  fireEvent(
    dragLayer,
    new MouseEvent("pointerdown", { bubbles: true, clientX: 10 }),
  );
  fireEvent(window, new MouseEvent("pointermove", { clientY: 10 }));
  expect(onBrandChange).toHaveBeenLastCalledWith("#80ff00");

  unmount();
  fireEvent(window, new MouseEvent("pointermove", { clientX: -10 }));
  expect(onBrandChange).toHaveBeenCalledTimes(1);
});
