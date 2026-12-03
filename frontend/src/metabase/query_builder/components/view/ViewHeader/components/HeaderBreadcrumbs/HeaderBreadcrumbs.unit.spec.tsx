import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";

import { HeadBreadcrumbs } from "./HeaderBreadcrumbs";

it("keeps focus and the visible draft when a preceding breadcrumb becomes visible", async () => {
  const title = (
    <input
      key="question-title"
      aria-label="Question title"
      defaultValue="Existing title"
    />
  );
  const { rerender } = renderWithProviders(<HeadBreadcrumbs parts={[title]} />);
  const textbox = screen.getByRole("textbox", { name: "Question title" });
  await userEvent.clear(textbox);
  await userEvent.type(textbox, "Unsaved title");
  expect(textbox).toHaveFocus();

  rerender(
    <HeadBreadcrumbs
      parts={[{ name: "Our analytics", model: "model" }, title]}
    />,
  );

  expect(screen.getByText("Our analytics")).toBeInTheDocument();
  expect(screen.getByRole("textbox", { name: "Question title" })).toHaveFocus();
  expect(screen.getByRole("textbox", { name: "Question title" })).toHaveValue(
    "Unsaved title",
  );
});
