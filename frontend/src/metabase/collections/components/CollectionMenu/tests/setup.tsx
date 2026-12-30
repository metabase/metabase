/* istanbul ignore file */
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupDashboardQuestionCandidatesEndpoint,
  setupStaleItemsEndpoint,
  setupUserKeyValueEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { dayjs } from "metabase/dayjs";
import { Route } from "metabase/router";
import type {
  Collection,
  DashboardQuestionCandidate,
  TokenFeatures,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { CollectionMenu } from "../CollectionMenu";

const THREE_MONTHS_AGO = dayjs()
  .startOf("day")
  .subtract(3, "months")
  .format("YYYY-MM-DD");

export interface SetupOpts {
  collection?: Collection;
  tokenFeatures?: TokenFeatures;
  isAdmin?: boolean;
  isPersonalCollectionChild?: boolean;
  enterprisePlugins?: Parameters<typeof setupEnterpriseOnlyPlugin>[0][];
  dashboardQuestionCandidates?: DashboardQuestionCandidate[];
  moveToDashboard?: boolean;
  numberOfCollectionItems?: number;
  numberOfStaleItems?: number;
  /**
   * The badges that the user has already seen in the collection menu.
   */
  seenBadges?: string[];
  isSyncedContentOfficial?: boolean;
}

export const setup = ({
  collection = createMockCollection(),
  tokenFeatures = createMockTokenFeatures(),
  isAdmin = false,
  enterprisePlugins,
  dashboardQuestionCandidates = [],
  moveToDashboard = false,
  numberOfCollectionItems = 10,
  numberOfStaleItems = 0,
  seenBadges = [],
  isSyncedContentOfficial = false,
}: SetupOpts) => {
  // We need a mock to get the total number of items in a collection, but we don't need to
  // access the data - only the total
  fetchMock.get(
    `path:/api/collection/${collection.id}/items`,
    ({ url }) => ({
      data: [],
      total:
        new URL(url).searchParams.get("limit") === "0"
          ? numberOfCollectionItems
          : 0,
    }),
    { name: "collection-item-count" },
  );
  setupDashboardQuestionCandidatesEndpoint(dashboardQuestionCandidates);
  setupUserKeyValueEndpoints({
    namespace: "indicator-menu",
    key: "collection-menu",
    value: seenBadges,
  });

  setupUserKeyValueEndpoints({
    namespace: "user_acknowledgement",
    key: "move-to-dashboard",
    value: moveToDashboard,
  });

  setupUserKeyValueEndpoints({
    namespace: "user_acknowledgement",
    key: "clean-stale-items",
    value: moveToDashboard,
  });

  const state = createMockState({
    settings: mockSettings({
      "token-features": tokenFeatures,
      "git-sync-enabled": isSyncedContentOfficial,
      "git-sync-mark-official": isSyncedContentOfficial,
    }),
    currentUser: createMockUser({ is_superuser: isAdmin }),
  });

  const onUpdateCollection = jest.fn();

  if (enterprisePlugins) {
    setupStaleItemsEndpoint(numberOfStaleItems, {
      collectionId: collection.id,
      beforeDate: THREE_MONTHS_AGO,
    });
    enterprisePlugins.forEach((plugin) => setupEnterpriseOnlyPlugin(plugin));
  }

  renderWithProviders(
    <>
      <Route
        path="/"
        element={
          <CollectionMenu
            collection={collection}
            isAdmin={isAdmin}
            onUpdateCollection={onUpdateCollection}
          />
        }
      />
    </>,
    { storeInitialState: state, initialRoute: "/", withRouter: true },
  );

  return { onUpdateCollection };
};

export const assertIndicatorVisible = async () => {
  await waitFor(() =>
    expect(
      screen
        .getByTestId("menu-indicator-root")
        .querySelector("[class*=indicator]"),
    ).toBeInTheDocument(),
  );
};

export const assertIndicatorHidden = async () => {
  await fetchMock.callHistory.flush();
  await waitFor(() =>
    expect(screen.queryByTestId("thing-is-loading")).not.toBeInTheDocument(),
  );
  expect(
    (await screen.findByTestId("menu-indicator-root")).querySelector(
      "[class*=indicator]",
    ),
  ).not.toBeInTheDocument();
};
