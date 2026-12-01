import { render, screen } from "__support__/ui";

import { ChevronLeftIcon } from "./chevronleft";

it("renders the named chevron at the requested size", () => {
  render(<ChevronLeftIcon size={24} />);

  const icon = screen.getByLabelText("chevronleft icon");
  expect(icon).toHaveAttribute("width", "24");
  expect(icon).toHaveAttribute("height", "24");
});
