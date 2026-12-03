import userEvent from "@testing-library/user-event";

import { render, screen } from "__support__/ui";

import { type Shortcut, Shortcuts } from "./Shortcuts";

it("keeps keyboard focus on a shortcut when an earlier shortcut disappears", async () => {
  const combine = jest.fn<void, []>();
  const extract = jest.fn<void, []>();
  const shortcuts: Shortcut[] = [
    {
      id: "combine",
      name: "Combine columns",
      icon: "combine",
      action: combine,
    },
    {
      id: "extract",
      name: "Extract columns",
      icon: "arrow_split",
      action: extract,
    },
  ];
  const { rerender } = render(<Shortcuts shortcuts={shortcuts} />);
  await userEvent.tab();
  await userEvent.tab();
  expect(screen.getByRole("button", { name: /Extract columns/ })).toHaveFocus();

  rerender(
    <Shortcuts shortcuts={shortcuts.filter(({ id }) => id === "extract")} />,
  );
  expect(screen.getByRole("button", { name: /Extract columns/ })).toHaveFocus();
  await userEvent.keyboard("{Enter}");
  expect(extract).toHaveBeenCalledTimes(1);
  expect(combine).not.toHaveBeenCalled();
});
