import userEvent from "@testing-library/user-event";

import {
  setupDashboardCreationEndpoints,
  setupDatabasesEndpoints,
  setupSearchEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { Route } from "metabase/router";
import {
  createMockUser,
  createMockUserMetabotPermissions,
} from "metabase-types/api/mocks";

import { PaletteModals } from "./PaletteModals";

function setup() {
  setupDatabasesEndpoints([]);
  setupDashboardCreationEndpoints();
  setupSearchEndpoints([]);
  setupUserMetabotPermissionsEndpoint(createMockUserMetabotPermissions());
  return renderWithProviders(
    <Route path="*" element={<PaletteModals isLoggedIn />} />,
    {
      withRouter: true,
      withKBar: true,
      storeInitialState: createMockState({
        currentUser: createMockUser(),
        settings: mockSettings({}),
      }),
    },
  );
}

describe("PaletteModals", () => {
  describe("keyboard shortcuts", () => {
    it("opens shortcuts with the global shortcut and closes with Escape", async () => {
      setup();
      await userEvent.keyboard("{Shift>}?{/Shift}");
      expect(
        await screen.findByRole("dialog", { name: "Shortcuts" }),
      ).toBeInTheDocument();
      await userEvent.keyboard("{Escape}");
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
    });

    it("closes shortcuts when the global shortcut is pressed again", async () => {
      setup();
      await userEvent.keyboard("{Shift>}?{/Shift}");
      expect(
        await screen.findByRole("dialog", { name: "Shortcuts" }),
      ).toBeInTheDocument();
      await userEvent.keyboard("{Shift>}?{/Shift}");
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
    });
  });

  describe("dashboard creation", () => {
    it("opens dashboard creation with the global shortcut and closes locally", async () => {
      setup();
      await userEvent.keyboard("cd");
      expect(
        await screen.findByRole("dialog", { name: "New dashboard" }),
      ).toBeInTheDocument();
      await userEvent.keyboard("{Escape}");
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
    });
  });

  describe("diagnostics", () => {
    it("opens diagnostics with the global shortcut and closes locally", async () => {
      setup();
      await userEvent.keyboard("{Control>}{F1}{/Control}");
      expect(
        await screen.findByRole("dialog", { name: /diagnostic information/i }),
      ).toBeInTheDocument();
      await userEvent.keyboard("{Escape}");
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
    });
  });
});
