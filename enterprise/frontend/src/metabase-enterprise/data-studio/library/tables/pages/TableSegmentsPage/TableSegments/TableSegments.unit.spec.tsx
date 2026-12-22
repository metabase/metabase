import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import type { ENTERPRISE_PLUGIN_NAME } from "__support__/enterprise-typed";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, within } from "__support__/ui";
import { Route } from "metabase/router";
import type {
  EnterpriseSettings,
  Table,
  TokenFeatures,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockSegment,
  createMockTable,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { TableSegments } from ".";

type SetupOpts = {
  isAdmin?: boolean;
  remoteSyncType?: EnterpriseSettings["git-sync-type"];
  table?: Partial<Table>;
};

const setup = ({
  isAdmin = true,
  remoteSyncType,
  table = {},
}: SetupOpts = {}) => {
  const mockTable = createMockTable({
    id: 1,
    db_id: 1,
    schema: "PUBLIC",
    collection: createMockCollection(),
    ...table,
  });

  const tokenFeatures: Partial<TokenFeatures> = {
    remote_sync: !!remoteSyncType,
  };
  const settings = mockSettings({
    "git-sync-type": remoteSyncType,
    "git-sync-enabled": !!remoteSyncType,
    "token-features": createMockTokenFeatures(tokenFeatures),
  });
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: isAdmin }),
    settings,
  });

  const enterprisePlugins: ENTERPRISE_PLUGIN_NAME[] = ["remote_sync"];
  enterprisePlugins.forEach(setupEnterpriseOnlyPlugin);

  renderWithProviders(
    <Route path="/" element={<TableSegments table={mockTable} />} />,
    {
      storeInitialState: state,
      withRouter: true,
    },
  );
};

describe("TableSegments", () => {
  describe("'new segment' link", () => {
    it("is rendered when user is an admin", () => {
      setup({ isAdmin: true });

      expect(
        screen.getByRole("link", { name: /New segment/i }),
      ).toBeInTheDocument();
    });

    it("is not rendered when user is not an admin", () => {
      setup({ isAdmin: false });

      expect(
        screen.queryByRole("link", { name: /New segment/i }),
      ).not.toBeInTheDocument();
    });

    it("is not rendered when remote sync is set to read-only", () => {
      setup({ isAdmin: true, remoteSyncType: "read-only" });

      expect(
        screen.queryByRole("link", { name: /New segment/i }),
      ).not.toBeInTheDocument();
    });

    it("is still rendered when remote sync is set to read-only but table is not published", () => {
      setup({
        isAdmin: true,
        remoteSyncType: "read-only",
        table: { collection: null },
      });

      expect(
        screen.getByRole("link", { name: /New segment/i }),
      ).toBeInTheDocument();
    });
  });

  describe("default segment badge", () => {
    const segments = [
      createMockSegment({ id: 1, name: "High Value" }),
      createMockSegment({ id: 2, name: "Active Users" }),
    ];

    it("marks only the segment matching table.default_segment_id", () => {
      setup({ table: { segments, default_segment_id: 1 } });

      const highValueItem = screen.getByRole("listitem", {
        name: "High Value, default segment",
      });
      const activeUsersItem = screen.getByRole("listitem", {
        name: "Active Users",
      });

      expect(within(highValueItem).getByText("Default")).toBeInTheDocument();
      expect(
        within(activeUsersItem).queryByText("Default"),
      ).not.toBeInTheDocument();
    });

    it.each([null, 999])(
      "omits the Default badge when table.default_segment_id is %s",
      (defaultSegmentId) => {
        setup({ table: { segments, default_segment_id: defaultSegmentId } });

        expect(screen.queryByText("Default")).not.toBeInTheDocument();
      },
    );
  });
});
