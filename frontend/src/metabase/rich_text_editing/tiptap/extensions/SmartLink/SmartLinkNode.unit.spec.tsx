import type { NodeViewProps } from "@tiptap/react";

import {
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupDashboardEndpoints,
  setupDatabaseEndpoints,
  setupDocumentEndpoints,
  setupNotFoundCardEndpoints,
  setupTableEndpoints,
  setupUnauthorizedCardEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { RouterProviderMemory } from "metabase/router";
import { productAnalysis } from "metabase/urls/product-analytics";
import {
  createMockCard,
  createMockCollection,
  createMockDashboard,
  createMockDatabase,
  createMockDocument,
  createMockTable,
} from "metabase-types/api/mocks";

import type { SuggestionModel } from "../shared/types";

import {
  SmartLinkComponent,
  type SmartLinkEntity,
  parseEntityUrl,
} from "./SmartLinkNode";

function createProps(
  model: SuggestionModel,
  entity: SmartLinkEntity | { id: number; label?: string },
  label?: string,
  updateAttributes?: NodeViewProps["updateAttributes"],
) {
  const node = { attrs: { entityId: entity.id, model, label } };
  // Unjustified type cast. FIXME
  return {
    node,
    updateAttributes: updateAttributes ?? jest.fn(),
  } as unknown as NodeViewProps;
}

function setup({
  entity,
  model,
  label,
  updateAttributes,
}: {
  model: SuggestionModel;
  entity: SmartLinkEntity;
  label?: string;
  updateAttributes?: NodeViewProps["updateAttributes"];
}) {
  const props = createProps(model, entity, label, updateAttributes);
  renderWithProviders(<SmartLinkComponent {...props} />, { withRouter: true });
}

describe("SmartLink", () => {
  describe("general", () => {
    it("renders cached label immediately while loading network data", async () => {
      const card = createMockCard({ name: "Network Card Name" });
      setupCardEndpoints(card);
      setup({ model: "card", entity: card, label: "Cached Card Name" });

      expect(screen.getByText("Cached Card Name")).toBeInTheDocument();
      expect(
        screen.queryByRole("img", { name: /hourglass/ }),
      ).not.toBeInTheDocument();
      // Eventually updates to network data
      expect(await screen.findByText("Network Card Name")).toBeInTheDocument();
      expect(screen.queryByText("Cached Card Name")).not.toBeInTheDocument();
    });

    it("updates missing labels for pasted smart links", async () => {
      const card = createMockCard({ id: 123, name: "Network Card Name" });
      const updateAttributes = jest.fn();

      setupCardEndpoints(card);
      setup({
        model: "card",
        entity: card,
        label: undefined,
        updateAttributes,
      });

      await waitFor(() => {
        expect(updateAttributes).toHaveBeenCalledWith({
          label: "Network Card Name",
        });
      });
    });
  });

  describe("for Card", () => {
    it("should link to the card with its current name instead of the cached label", async () => {
      const card = createMockCard({ name: "Current Card Name" });
      setupCardEndpoints(card);
      setup({ model: "card", entity: card, label: "cached name" });

      expect(
        await screen.findByRole("link", { name: /Current Card Name/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("link", { name: /cached name/ }),
      ).not.toBeInTheDocument();
    });

    it("should render 'No access' when the user cannot see the card", async () => {
      const card = createMockCard({ name: "Secret Card" });
      setupUnauthorizedCardEndpoints(card);
      setup({ model: "card", entity: card, label: "cached name" });

      expect(await screen.findByText("No access")).toBeInTheDocument();
      expect(
        screen.getByRole("img", { name: /eye_crossed_out/ }),
      ).toBeInTheDocument();
      expect(screen.queryByRole("link")).not.toBeInTheDocument();
    });

    it("should render the name of a card", async () => {
      const card = createMockCard({
        name: "My Card",
      });

      setupCardEndpoints(card);
      setup({ model: "card", entity: card });

      await waitFor(() => {
        expect(screen.getByText("My Card")).toBeInTheDocument();
      });
    });
  });

  describe("for Product analysis", () => {
    it("should link to the analysis page with its name", async () => {
      const analysis = createMockCard({
        id: 7,
        name: "Weekly habit",
        type: "product-analysis",
      });

      setupCardEndpoints(analysis);
      setup({ model: "product-analysis", entity: analysis });

      expect(
        await screen.findByRole("link", { name: /Weekly habit/ }),
      ).toHaveAttribute(
        "href",
        expect.stringMatching(/^\/product-analysis\/7/),
      );
    });

    it("should say it failed to load an analysis without naming its model", async () => {
      setupNotFoundCardEndpoints(7);
      setup({
        model: "product-analysis",
        entity: createMockCard({ id: 7, type: "product-analysis" }),
      });

      expect(await screen.findByText("Failed to load")).toBeInTheDocument();
      expect(screen.queryByText(/product-analysis/)).not.toBeInTheDocument();
    });
  });

  describe("for Dashboard", () => {
    it("should render the name of a dashboard", async () => {
      const dashboard = createMockDashboard({
        name: "My Dashboard",
      });

      setupDashboardEndpoints(dashboard);
      setup({ model: "dashboard", entity: dashboard });

      await waitFor(() => {
        expect(screen.getByText("My Dashboard")).toBeInTheDocument();
      });
    });
  });

  describe("for Collection", () => {
    it("should render the name of a collection", async () => {
      const collection = createMockCollection({
        name: "My Collection",
      });

      setupCollectionByIdEndpoint({ collections: [collection] });
      setup({ model: "collection", entity: collection });

      await waitFor(() => {
        expect(screen.getByText("My Collection")).toBeInTheDocument();
      });
    });
  });

  describe("for Table", () => {
    it("should render the display name of a table when possible", async () => {
      const table = createMockTable({
        name: "TABLE_A",
        display_name: "Table A",
      });

      setupTableEndpoints(table);
      setup({ model: "table", entity: table });

      await waitFor(() => {
        expect(screen.getByText("Table A")).toBeInTheDocument();
      });
      expect(screen.queryByText("TABLE_A")).not.toBeInTheDocument();
    });

    it("should fall back to the name of a table when not possible", async () => {
      const table = createMockTable({
        name: "TABLE_A",
        display_name: "",
      });

      setupTableEndpoints(table);
      setup({ model: "table", entity: table });

      await waitFor(() => {
        expect(screen.getByText("TABLE_A")).toBeInTheDocument();
      });
    });
  });

  describe("for Database", () => {
    it("should render the name of a database", async () => {
      const database = createMockDatabase({
        name: "DATABASE_A",
      });

      setupDatabaseEndpoints(database);
      setup({ model: "database", entity: database });

      await waitFor(() => {
        expect(screen.getByText("DATABASE_A")).toBeInTheDocument();
      });
    });
  });

  describe("for Document", () => {
    it("should render the name of a document", async () => {
      const document = createMockDocument({
        name: "My Document",
      });

      setupDocumentEndpoints(document);
      setup({ model: "document", entity: document });

      await waitFor(() => {
        expect(screen.getByText("My Document")).toBeInTheDocument();
      });
    });
  });

  describe("link generation", () => {
    it("should include subpath in link href when router has basename", async () => {
      const dashboard = createMockDashboard({
        id: 456,
        name: "Subpath Dashboard",
      });

      setupDashboardEndpoints(dashboard);

      const props = createProps("dashboard", dashboard);
      renderWithProviders(
        <RouterProviderMemory
          initialRoute="/subpath"
          basename="/subpath"
          routes={[{ path: "*", element: <SmartLinkComponent {...props} /> }]}
        />,
      );

      await waitFor(() => {
        expect(screen.getByText("Subpath Dashboard")).toBeInTheDocument();
      });

      const link = screen.getByText("Subpath Dashboard").closest("a");
      expect(link).toHaveAttribute(
        "href",
        "/subpath/dashboard/456-subpath-dashboard",
      );
    });

    it("should work correctly without subpath", async () => {
      const dashboard = createMockDashboard({
        id: 789,
        name: "No Subpath Dashboard",
      });

      setupDashboardEndpoints(dashboard);

      const props = createProps("dashboard", dashboard);
      renderWithProviders(
        <RouterProviderMemory
          initialRoute="/"
          routes={[{ path: "*", element: <SmartLinkComponent {...props} /> }]}
        />,
      );

      await waitFor(() => {
        expect(screen.getByText("No Subpath Dashboard")).toBeInTheDocument();
      });

      const link = screen.getByText("No Subpath Dashboard").closest("a");
      expect(link).toHaveAttribute(
        "href",
        "/dashboard/789-no-subpath-dashboard",
      );
    });
  });

  describe("parseEntityUrl", () => {
    it("should parse a product analysis URL", () => {
      expect(
        parseEntityUrl(`${window.location.origin}${productAnalysis(7)}`),
      ).toEqual({ entityId: 7, model: "product-analysis" });
    });
  });
});
