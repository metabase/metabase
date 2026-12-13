import userEvent from "@testing-library/user-event";
import type { ComponentProps } from "react";

import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupSearchEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { NewDashboardModal } from "metabase/common/CreateDashboard/NewDashboardModal";
import type { ErrorDiagnosticModalWrapper } from "metabase/common/components/ErrorPages";
import { Route } from "metabase/router";
import {
  createMockCollection,
  createMockUser,
  createMockUserMetabotPermissions,
} from "metabase-types/api/mocks";

import { PaletteModals } from "./PaletteModals";

jest.mock("metabase/common/CreateDashboard/NewDashboardModal", () => ({
  NewDashboardModal: ({
    onClose,
  }: ComponentProps<typeof NewDashboardModal>) => (
    <div role="dialog" aria-label="New dashboard">
      <button onClick={onClose}>Cancel</button>
    </div>
  ),
}));
jest.mock("metabase/common/components/ErrorPages", () => ({
  ErrorDiagnosticModalWrapper: ({
    onClose,
  }: ComponentProps<typeof ErrorDiagnosticModalWrapper>) => (
    <div role="dialog" aria-label="Diagnostics">
      <button onClick={onClose}>Cancel</button>
    </div>
  ),
}));

function setup() {
  setupDatabasesEndpoints([]);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root", can_write: true })],
  });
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
  });

  describe("dashboard creation", () => {
    it("opens dashboard creation with the global shortcut and closes locally", async () => {
      setup();
      await userEvent.keyboard("cd");
      expect(
        await screen.findByRole("dialog", { name: "New dashboard" }),
      ).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
  });

  describe("diagnostics", () => {
    it("opens diagnostics with the global shortcut and closes locally", async () => {
      setup();
      await userEvent.keyboard("{Control>}{F1}{/Control}");
      expect(
        await screen.findByRole("dialog", { name: "Diagnostics" }),
      ).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
  });
});
