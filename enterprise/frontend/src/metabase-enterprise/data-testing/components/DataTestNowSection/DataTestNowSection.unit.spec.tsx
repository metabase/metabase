import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen, within } from "__support__/ui";

import { DataTestNowSection } from "./DataTestNowSection";

const DESCRIPTION = "The query reads this as the current time.";

type SetupOpts = {
  now: string | null;
  systemTimezone?: string;
};

function setup({ now, systemTimezone }: SetupOpts) {
  renderWithProviders(
    <DataTestNowSection description={DESCRIPTION} now={now} />,
    {
      storeInitialState: {
        settings: mockSettings({ "system-timezone": systemTimezone }),
      },
    },
  );
}

function getCurrentTimeSection() {
  return screen.getByRole("region", { name: "Current time" });
}

describe("DataTestNowSection", () => {
  it("shows the time in the instance time zone", () => {
    setup({ now: "2026-10-13T07:30:00Z", systemTimezone: "Europe/Berlin" });

    expect(
      within(getCurrentTimeSection()).getByText("Oct 13, 2026 9:30 AM"),
    ).toBeInTheDocument();
  });

  it("shows the time with the offset the API returns when the instance has no time zone", () => {
    setup({ now: "2026-10-13T09:30:00+02:00" });

    expect(
      within(getCurrentTimeSection()).getByText("Oct 13, 2026 9:30 AM"),
    ).toBeInTheDocument();
  });

  it("shows the description", () => {
    setup({ now: "2026-10-13T00:00:00Z" });

    expect(
      within(getCurrentTimeSection()).getByText(DESCRIPTION),
    ).toBeInTheDocument();
  });

  it("shows the time as the API returns it when it cannot be read as a date", () => {
    setup({ now: "2026-10-13T09:30:00+05:30:15" });

    expect(
      within(getCurrentTimeSection()).getByText("2026-10-13T09:30:00+05:30:15"),
    ).toBeInTheDocument();
  });

  it("shows nothing when the test uses the real current time", () => {
    setup({ now: null });

    expect(
      screen.queryByRole("region", { name: "Current time" }),
    ).not.toBeInTheDocument();
  });
});
