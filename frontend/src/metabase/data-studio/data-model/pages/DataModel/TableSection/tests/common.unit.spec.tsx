import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupCollectionByIdEndpoint } from "__support__/server-mocks";
import { screen, waitFor, within } from "__support__/ui";
import * as DataStudioAnalytics from "metabase/common/data-studio/analytics";
import {
  createMockCollection,
  createMockDatabase,
  createMockSegment,
  createMockTable,
  createMockTransform,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  createOrdersCreatedAtField,
  createOrdersQuantityField,
} from "metabase-types/api/mocks/presets";

import { type SetupOpts, setup } from "./setup";

describe("TableSection", () => {
  it("should link to table page", () => {
    const table = createMockTable({ id: 42, display_name: "Order Lines" });
    setup({ table });

    expect(screen.getByLabelText("Go to this table")).toHaveAttribute(
      "href",
      "/table/42-order-lines",
    );
  });

  describe("actions menu", () => {
    it("should expose the sync actions in the actions menu", async () => {
      setup();

      await userEvent.click(
        screen.getByRole("button", { name: "More actions" }),
      );

      expect(
        await screen.findByRole("menuitem", { name: /Re-sync schema/ }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: /Re-scan field values/ }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: /Discard cached field values/ }),
      ).toBeInTheDocument();
    });

    it("should trigger a field values rescan from the actions menu", async () => {
      const table = createMockTable();
      setup({ table });

      await userEvent.click(
        screen.getByRole("button", { name: "More actions" }),
      );
      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Re-scan field values/ }),
      );

      await waitFor(() => {
        expect(
          fetchMock.callHistory.calls(
            "path:/api/data-studio/table/rescan-values",
            { method: "POST" },
          ),
        ).toHaveLength(1);
      });
    });

    it("should expose the schema viewer for this table in the actions menu", async () => {
      const database = createMockDatabase({ id: 7 });
      setup({
        database,
        table: createMockTable({
          id: 42,
          db_id: 7,
          schema: "analytics",
          db: database,
        }),
      });

      await userEvent.click(
        screen.getByRole("button", { name: "More actions" }),
      );

      expect(
        await screen.findByRole("menuitem", { name: /View schema/ }),
      ).toHaveAttribute(
        "href",
        "/data-studio/schema-viewer?database-id=7&schema=analytics&table-ids=42",
      );
    });

    it("should not expose sync actions when the database is datawarehouse attached", () => {
      setup({
        database: createMockDatabase({ is_attached_dwh: true }),
      });

      // With no sync actions and no source replacement, the menu collapses to a
      // standalone schema viewer link rather than a "More actions" menu.
      expect(
        screen.getByRole("link", { name: /View schema/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "More actions" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("tabs", () => {
    it("should render Fields and Segments tabs", () => {
      setup({ activeTab: "field" });

      expect(screen.getByRole("tab", { name: /Fields/i })).toBeInTheDocument();
      expect(
        screen.getByRole("tab", { name: /Segments/i }),
      ).toBeInTheDocument();
    });

    it("should show Fields tab as selected when activeTab is field", () => {
      setup({ activeTab: "field" });

      expect(screen.getByRole("tab", { name: /Fields/i })).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(screen.getByRole("tab", { name: /Segments/i })).toHaveAttribute(
        "aria-selected",
        "false",
      );
    });

    it("should show Segments tab as selected when activeTab is segments", () => {
      setup({ activeTab: "segments" });

      expect(screen.getByRole("tab", { name: /Segments/i })).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(screen.getByRole("tab", { name: /Fields/i })).toHaveAttribute(
        "aria-selected",
        "false",
      );
    });

    it("should show segment list content in segments tab", () => {
      const segments = [createMockSegment({ id: 1, name: "Test Segment" })];
      setup({ activeTab: "segments", segments });

      expect(screen.getByText("Test Segment")).toBeInTheDocument();
    });

    it("should show empty state when no segments exist in segments tab", () => {
      setup({ activeTab: "segments", segments: [] });

      expect(screen.getByText("No segments yet")).toBeInTheDocument();
    });
  });

  describe("read-only table", () => {
    const READ_ONLY_TABLE = createMockTable({
      db: createMockDatabase(),
      can_write: false,
      fields: [createOrdersQuantityField()],
    });

    it("shows the details of a table that cannot be written as read-only", async () => {
      setup({ table: READ_ONLY_TABLE });

      expect(
        screen.getByPlaceholderText("Give this table a name"),
      ).toHaveAttribute("readonly");
      expect(
        screen.getByPlaceholderText("Give this table a description"),
      ).toHaveAttribute("readonly");
      expect(
        screen.getByPlaceholderText("Pick someone, or type an email"),
      ).toBeDisabled();
      expect(
        screen.getByPlaceholderText("Select visibility layer"),
      ).toBeDisabled();
      expect(screen.getByPlaceholderText("Select entity type")).toBeDisabled();
      expect(
        screen.getByPlaceholderText("Select a data source"),
      ).toBeDisabled();

      await userEvent.click(
        screen.getByRole("button", { name: "More actions" }),
      );
      expect(
        await screen.findByRole("menuitem", { name: /Re-sync schema/ }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: /Re-scan field values/ }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: /Discard cached field values/ }),
      ).toBeInTheDocument();
    });

    it("shows the required filter of a table that cannot be written as read-only", () => {
      setup({
        table: {
          ...READ_ONLY_TABLE,
          fields: [createOrdersCreatedAtField()],
          required_filter_field_id: ORDERS.CREATED_AT,
        },
        segments: [createMockSegment({ id: 1, name: "Active orders" })],
      });

      expect(screen.getByText("Required filter")).toBeInTheDocument();
      expect(
        screen.getByRole("combobox", {
          name: "Field that must be filtered on",
        }),
      ).toBeDisabled();
      expect(
        screen.getByRole("button", {
          name: "Default filter (Recommended) No default filter",
        }),
      ).toBeDisabled();
      expect(
        screen.getByRole("combobox", { name: "Default segment" }),
      ).toBeDisabled();
    });

    it("shows the fields of a table that cannot be written as read-only", () => {
      setup({ table: READ_ONLY_TABLE, activeTab: "field" });

      expect(
        screen.queryByRole("button", { name: /Sorting/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.getByPlaceholderText("Give this field a name"),
      ).toBeDisabled();
    });

    it("keeps the details and fields of a writable table editable", () => {
      setup({
        table: { ...READ_ONLY_TABLE, can_write: true },
        activeTab: "field",
      });

      expect(screen.getByRole("button", { name: /Sorting/ })).toBeEnabled();
      expect(
        screen.getByPlaceholderText("Give this field a name"),
      ).toBeEnabled();
    });
  });

  describe("table created by a transform (metabase#69904)", () => {
    it("says the transform is not available when the table has no transform", () => {
      setup({
        table: createMockTable({
          data_source: "metabase-transform",
          transform: null,
        }),
      });

      expect(
        within(screen.getByTestId("table-section")).getByText(
          "Transform not available",
        ),
      ).toBeInTheDocument();
    });

    it("links to the transform when it still exists", () => {
      setup({
        table: createMockTable({
          data_source: "metabase-transform",
          transform: createMockTransform({ id: 12, name: "Orders transform" }),
        }),
      });

      expect(
        screen.getByRole("link", { name: /Orders transform/ }),
      ).toHaveAttribute("href", "/data-studio/transforms/12-orders-transform");
      expect(
        screen.queryByText("Transform not available"),
      ).not.toBeInTheDocument();
    });
  });

  describe("required filter and default segment", () => {
    it.each([
      ["unpublished", null],
      ["published", createMockCollection()],
    ])(
      "renders the section controls in Details for %s tables",
      (_, collection) => {
        if (collection !== null) {
          setupCollectionByIdEndpoint({ collections: [collection] });
        }
        setup({
          table: createMockTable({
            collection,
            fields: [createOrdersCreatedAtField()],
          }),
        });

        expect(screen.getByText("Required filter")).toBeInTheDocument();
        expect(
          screen.getByRole("combobox", {
            name: "Field that must be filtered on",
          }),
        ).toBeInTheDocument();
        expect(screen.getByText("Default segment")).toBeInTheDocument();
      },
    );

    it("shows a Create a segment link when the table has no segments and the user is an admin, and tracks clicks", async () => {
      const trackSpy = jest.spyOn(
        DataStudioAnalytics,
        "trackSegmentCreateStarted",
      );
      try {
        const database = createMockDatabase({ id: 7 });
        setup({
          database,
          table: createMockTable({
            id: 42,
            db_id: 7,
            schema: "analytics",
            db: database,
            collection: null,
          }),
          segments: [],
          isAdmin: true,
        });

        expect(
          screen.getByText("This table has no segments yet."),
        ).toBeInTheDocument();
        const createLink = screen.getByRole("link", {
          name: "Create a segment",
        });
        expect(createLink).toHaveAttribute(
          "href",
          "/data-studio/data/database/7/schema/7:analytics/table/42/segments/new",
        );

        await userEvent.click(createLink);

        expect(trackSpy).toHaveBeenCalledTimes(1);
        expect(trackSpy).toHaveBeenCalledWith("data_studio_segments", 42);
      } finally {
        trackSpy.mockRestore();
      }
    });

    it.each<{
      description: string;
      published: boolean;
      opts: Omit<SetupOpts, "table" | "segments">;
      expectedVisible: boolean;
    }>([
      {
        description: "entitled data analyst on unpublished table",
        published: false,
        opts: {
          isAdmin: false,
          isDataAnalyst: true,
          tokenFeatures: { advanced_permissions: true },
        },
        expectedVisible: true,
      },
      {
        description: "admin on published table under writable remote sync",
        published: true,
        opts: { isAdmin: true, remoteSyncType: "read-write" },
        expectedVisible: true,
      },
      {
        description: "admin on unpublished table under read-only remote sync",
        published: false,
        opts: { isAdmin: true, remoteSyncType: "read-only" },
        expectedVisible: true,
      },
      {
        description: "user without Data Studio segment write access",
        published: false,
        opts: { isAdmin: false, isDataAnalyst: false },
        expectedVisible: false,
      },
      {
        description: "admin on published table under read-only remote sync",
        published: true,
        opts: { isAdmin: true, remoteSyncType: "read-only" },
        expectedVisible: false,
      },
    ])(
      "gates the Create a segment link for $description",
      ({ published, opts, expectedVisible }) => {
        const collection = published ? createMockCollection() : null;
        if (collection !== null) {
          setupCollectionByIdEndpoint({ collections: [collection] });
        }
        setup({
          table: createMockTable({ collection }),
          segments: [],
          ...opts,
        });

        expect(
          screen.getByText("This table has no segments yet."),
        ).toBeInTheDocument();
        expect(
          screen.queryByRole("link", { name: "Create a segment" }) !== null,
        ).toBe(expectedVisible);
      },
    );
  });
});
