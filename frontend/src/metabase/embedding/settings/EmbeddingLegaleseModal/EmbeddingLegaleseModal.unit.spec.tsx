import userEvent from "@testing-library/user-event";
import type { RouteResponse } from "fetch-mock";

import {
  findRequests,
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
  setupUpdateSettingsEndpoint,
  setupUpdateSettingsResponse,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { createMockSettings } from "metabase-types/api/mocks";

import { EmbeddingLegaleseModal } from "./EmbeddingLegaleseModal";

interface SetupOpts {
  settingKey?: "enable-embedding-modular" | "enable-embedding-sdk";
  updateResponse?: RouteResponse;
}

const setup = ({
  settingKey = "enable-embedding-modular",
  updateResponse,
}: SetupOpts = {}) => {
  const onClose = jest.fn((): void => undefined);

  setupPropertiesEndpoints(createMockSettings());
  setupSettingsEndpoints([]);
  if (updateResponse) {
    setupUpdateSettingsResponse(updateResponse);
  } else {
    setupUpdateSettingsEndpoint();
  }

  renderWithProviders(
    <EmbeddingLegaleseModal opened onClose={onClose} settingKey={settingKey} />,
  );

  return { onClose };
};

describe("EmbeddingLegaleseModal", () => {
  it("should enable modular embedding, dismiss the terms and close the modal when the user clicks Accept", async () => {
    const { onClose } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Agree" }), {
      delay: null,
    });

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(1);
    const [{ body }] = puts;

    expect(body).toEqual({
      "enable-embedding-modular": true,
      "show-modular-embed-terms": false,
    });

    await waitFor(() => {
      expect(onClose).toHaveBeenCalled();
    });
  });

  it("should enable the React SDK, dismiss the terms and close the modal when opened from its toggle", async () => {
    const { onClose } = setup({ settingKey: "enable-embedding-sdk" });

    await userEvent.click(screen.getByRole("button", { name: "Agree" }), {
      delay: null,
    });

    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(1);
    const [{ body }] = puts;

    expect(body).toEqual({
      "enable-embedding-sdk": true,
      "show-modular-embed-terms": false,
    });

    await waitFor(() => {
      expect(onClose).toHaveBeenCalled();
    });
  });

  it("shows a failed settings update and lets the user retry without closing", async () => {
    let shouldFail = true;
    const { onClose } = setup({
      updateResponse: () => ({ status: shouldFail ? 400 : 204 }),
    });

    const agree = screen.getByRole("button", { name: "Agree" });
    await userEvent.click(agree);

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "Couldn't enable embedding. Please try again.",
    );
    expect(onClose).not.toHaveBeenCalled();
    expect(agree).toBeEnabled();

    shouldFail = false;
    await userEvent.click(agree);
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(await findRequests("PUT")).toHaveLength(2);
  });

  it("should not update settings when the user clicks Decline", async () => {
    const { onClose } = setup();
    await userEvent.click(screen.getByText("Cancel"));
    expect(onClose).toHaveBeenCalled();
    const puts = await findRequests("PUT");
    expect(puts).toHaveLength(0);
  });
});
