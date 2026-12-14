import userEvent from "@testing-library/user-event";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import type { Settings } from "metabase-types/api";
import {
  createMockSettings,
  createMockTokenFeatures,
  createMockVersion,
} from "metabase-types/api/mocks";

import { AboutModal } from "./AboutModal";

type SetupOpts = {
  settings?: Settings;
};

function setup({ settings = createMockSettings() }: SetupOpts = {}) {
  reinitialize();
  const settingsState = mockSettings(settings);
  setupEnterprisePlugins();
  const onClose = jest.fn<void, []>();
  renderWithProviders(<AboutModal opened onClose={onClose} />, {
    storeInitialState: createMockState({ settings: settingsState }),
  });
  return { onClose };
}

describe("AboutModal", () => {
  describe("version information", () => {
    it("shows release version and build date without development metadata", () => {
      setup({
        settings: createMockSettings({
          version: createMockVersion({
            tag: "v1.2.3",
            date: "2026-12-01",
            hash: "abcdef",
          }),
        }),
      });
      expect(screen.getByText(/You're on version/)).toHaveTextContent("v1.2.3");
      expect(screen.getByText(/Built on/)).toHaveTextContent("2026-12-01");
      expect(screen.queryByText(/abcdef/)).not.toBeInTheDocument();
    });

    it("shows development version metadata", () => {
      setup({
        settings: createMockSettings({
          version: createMockVersion({ tag: "vLOCAL_DEV", hash: "abcdef" }),
        }),
      });
      expect(screen.getByText("Hash: abcdef")).toBeInTheDocument();
    });
  });

  describe("branding", () => {
    it("shows the Metabase trademark by default", () => {
      setup();
      expect(
        screen.getByText("Metabase is a Trademark of Metabase, Inc"),
      ).toBeInTheDocument();
    });

    it("uses custom branding without the trademark", () => {
      setup({
        settings: createMockSettings({
          "application-name": "Acme",
          "application-logo-url": "data:image/png;base64,iVBORw0KGgo=",
          "token-features": createMockTokenFeatures({ whitelabel: true }),
        }),
      });
      expect(
        screen.getByRole("dialog", { name: "Thanks for using Acme!" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByText("Metabase is a Trademark of Metabase, Inc"),
      ).not.toBeInTheDocument();
    });
  });

  describe("closing", () => {
    it("calls onClose when dismissed", async () => {
      const { onClose } = setup();
      await userEvent.keyboard("{Escape}");
      expect(onClose).toHaveBeenCalledTimes(1);
    });
  });
});
