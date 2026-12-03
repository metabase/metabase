import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import type {
  ArbitraryCustomDestinationClickBehavior,
  CardDisplayType,
  ClickBehavior,
} from "metabase-types/api";
import {
  createMockCard,
  createMockDashboardCard,
} from "metabase-types/api/mocks";

import { CustomURLPicker } from "./CustomURLPicker";

interface SetupOpts {
  display?: CardDisplayType;
}

function setup({ display = "line" }: SetupOpts = {}) {
  const updateSettings = jest.fn<void, [ClickBehavior]>();
  const clickBehavior: ArbitraryCustomDestinationClickBehavior = {
    type: "link",
    linkType: "url",
    linkTemplate: "",
  };

  renderWithProviders(
    <CustomURLPicker
      dashcard={createMockDashboardCard({
        card: createMockCard({ display }),
      })}
      clickBehavior={clickBehavior}
      parameters={[]}
      updateSettings={updateSettings}
    />,
  );

  return { updateSettings };
}

describe("CustomURLPicker", () => {
  it("focuses URL input when modal opens", async () => {
    setup();

    expect(
      await screen.findByPlaceholderText(/e\.g\. http:\/\/acme\.com/),
    ).toHaveFocus();
  });

  it("submits URL when pressing Enter in URL input", async () => {
    const { updateSettings } = setup();

    await userEvent.type(
      await screen.findByPlaceholderText(/e\.g\. http:\/\/acme\.com/),
      "https://example.com{Enter}",
    );

    expect(updateSettings).toHaveBeenCalledTimes(1);
    expect(updateSettings).toHaveBeenCalledWith(
      expect.objectContaining({ linkTemplate: "https://example.com" }),
    );
  });

  it("submits the current URL with Done", async () => {
    const { updateSettings } = setup();

    expect(screen.getByRole("button", { name: "Done" })).toBeDisabled();
    await userEvent.type(
      await screen.findByRole("textbox", { name: "URL" }),
      "https://example.com/details",
    );
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(updateSettings).toHaveBeenCalledTimes(1);
    expect(updateSettings).toHaveBeenCalledWith(
      expect.objectContaining({
        linkTemplate: "https://example.com/details",
      }),
    );
  });

  it("submits URL and link text when pressing Enter in link text input", async () => {
    const { updateSettings } = setup({ display: "table" });

    await userEvent.type(
      await screen.findByRole("textbox", { name: "URL" }),
      "https://example.com",
    );
    await userEvent.type(
      screen.getByRole("textbox", { name: "Customize link text (optional)" }),
      "Details{Enter}",
    );

    expect(updateSettings).toHaveBeenCalledTimes(1);
    expect(updateSettings).toHaveBeenCalledWith(
      expect.objectContaining({
        linkTemplate: "https://example.com",
        linkTextTemplate: "Details",
      }),
    );
  });

  it("does not submit empty URL when pressing Enter", async () => {
    const { updateSettings } = setup();

    await userEvent.type(
      await screen.findByPlaceholderText(/e\.g\. http:\/\/acme\.com/),
      "{Enter}",
    );

    expect(updateSettings).not.toHaveBeenCalled();
    expect(screen.getByRole("dialog")).toBeInTheDocument();
  });
});
