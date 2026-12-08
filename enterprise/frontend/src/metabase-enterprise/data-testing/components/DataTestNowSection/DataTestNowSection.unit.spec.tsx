import { renderWithProviders, screen } from "__support__/ui";

import { DataTestNowSection } from "./DataTestNowSection";

type SetupOpts = {
  now: string | null;
};

function setup({ now }: SetupOpts) {
  renderWithProviders(<DataTestNowSection now={now} />);
}

describe("DataTestNowSection", () => {
  it("shows a UTC time as UTC", () => {
    setup({ now: "2026-10-13T00:00:00Z" });

    expect(
      screen.getByRole("region", { name: "Current time" }),
    ).toHaveTextContent("Oct 13, 2026 12:00 AM (UTC)");
  });

  it("shows a time in the offset it was written in", () => {
    setup({ now: "2026-10-13T09:30:00+02:00" });

    expect(
      screen.getByRole("region", { name: "Current time" }),
    ).toHaveTextContent("Oct 13, 2026 9:30 AM (UTC+02:00)");
  });

  it("shows nothing when the test uses the real current time", () => {
    setup({ now: null });

    expect(
      screen.queryByRole("region", { name: "Current time" }),
    ).not.toBeInTheDocument();
  });
});
