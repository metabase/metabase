import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import type { ServerCodeSampleConfig } from "metabase/embedding/types";

import { OverviewSettings } from "./OverviewSettings";

it("preserves the selected client language when only the server snippet text changes", async () => {
  const serverExample: ServerCodeSampleConfig = {
    id: "node",
    name: "Node.js",
    source: "const iframeUrl = '/embed/dashboard/1';",
    parametersSource: "",
    getIframeQuerySource: "",
    embedOption: "pug",
    language: "typescript",
  };
  function renderSettings(selectedServerCodeOption: ServerCodeSampleConfig) {
    return (
      <OverviewSettings
        resourceType="dashboard"
        serverEmbedCodeSlot={null}
        selectedServerCodeOption={selectedServerCodeOption}
        onClientCodeCopy={() => undefined}
      />
    );
  }

  const { rerender } = renderWithProviders(renderSettings(serverExample));
  const picker = screen.getByTestId("embed-frontend-select-button");
  expect(picker).toHaveValue("Pug / Jade");
  await userEvent.click(picker);
  await userEvent.click(await screen.findByRole("option", { name: "JSX" }));
  expect(picker).toHaveValue("JSX");

  rerender(
    renderSettings({
      ...serverExample,
      source: "const iframeUrl = '/embed/dashboard/2';",
    }),
  );
  expect(picker).toHaveValue("JSX");

  rerender(
    renderSettings({ ...serverExample, id: "rails", embedOption: "erb" }),
  );
  expect(picker).toHaveValue("ERB");
});
