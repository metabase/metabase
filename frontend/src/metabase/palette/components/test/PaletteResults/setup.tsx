import { VisualState, useKBar } from "kbar";
import { useEffect } from "react";
import _ from "underscore";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupRecentViewsEndpoints,
  setupSearchEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  createMockAdminAppState,
  createMockAdminState,
  createMockState,
} from "__support__/state";
import { renderWithProviders } from "__support__/ui";
import { Api } from "metabase/api";
import { listTag } from "metabase/api/tags";
import { PaletteModals } from "metabase/palette/components/PaletteModals";
import { useCommandPalette } from "metabase/palette/hooks/useCommandPalette";
import { useDispatch } from "metabase/redux";
import { Route, useLocation } from "metabase/router";
import { parseSearchQuery } from "metabase/utils/browser";
import type {
  Collection,
  CollectionItem,
  Database,
  RecentItem,
  SearchResult,
  Settings,
  TokenFeatures,
  UserMetabotPermissions,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
  createMockDatabase,
  createMockRecentCollectionItem,
  createMockRecentModel,
  createMockTokenFeatures,
  createMockUser,
  createMockUserMetabotPermissions,
  createMockUserPermissions,
} from "metabase-types/api/mocks";

import { PaletteResults } from "../../PaletteResults";

const TestComponent = ({
  q,
  isLoggedIn,
}: {
  q?: string;
  isLoggedIn: boolean;
}) => {
  const location = useLocation();
  const locationQuery = parseSearchQuery(location.search);
  const {
    searchRequestId,
    searchFulfilledAt,
    searchResults,
    liveSearchTerm,
    debouncedSearchTerm,
  } = useCommandPalette({
    disabled: false,
    locationQuery,
  });

  const { query } = useKBar();
  const dispatch = useDispatch();

  useEffect(() => {
    query.setVisualState(VisualState.showing);
    if (q) {
      query.setSearch(q);
    }
  }, [q, query]);

  return (
    <>
      <button
        aria-label="Search for dashboard"
        onClick={() => query.setSearch("dashboard")}
      />
      <button
        aria-label="Search for ques"
        onClick={() => query.setSearch("ques")}
      />
      <button
        aria-label="Invalidate search results"
        onClick={() => dispatch(Api.util.invalidateTags([listTag("card")]))}
      />
      <button
        aria-label="Hide palette"
        onClick={() => query.setVisualState(VisualState.hidden)}
      />
      <button
        aria-label="Show palette"
        onClick={() => query.setVisualState(VisualState.showing)}
      />
      <PaletteModals isLoggedIn={isLoggedIn} />
      <PaletteResults
        locationQuery={locationQuery}
        searchRequestId={searchRequestId}
        searchFulfilledAt={searchFulfilledAt}
        searchResults={searchResults}
        liveSearchTerm={liveSearchTerm}
        debouncedSearchTerm={debouncedSearchTerm}
      />
    </>
  );
};

const DATABASE = createMockDatabase();

const collection_1 = createMockCollection({
  name: "lame collection",
  id: 3,
});

//Verified, but no collection details present
const model_1 = createMockCollectionItem({
  model: "dataset",
  name: "Foo Question",
  moderated_status: "verified",
  id: 1,
});

const model_2 = createMockCollectionItem({
  model: "dataset",
  name: "Bar Question",
  collection: collection_1,
  id: 2,
});

const dashboard = createMockCollectionItem({
  model: "dashboard",
  name: "Bar Dashboard",
  collection: collection_1,
  description: "Such Bar. Much Wow.",
});

const recents_1 = createMockRecentModel({
  ..._.pick(model_1, "id", "name"),
  moderated_status: "verified",
  parent_collection: {
    id: "root",
    name: "Our analytics",
  },
});
const recents_2 = createMockRecentCollectionItem({
  ..._.pick(dashboard, "id", "name"),
  model: "dashboard",
  parent_collection: {
    // Unjustified type cast. FIXME
    id: dashboard.collection?.id as number,
    // Unjustified type cast. FIXME
    name: dashboard.collection?.name as string,
  },
});

const TOKEN_FEATURES: Partial<TokenFeatures> = {
  content_verification: true,
};

export interface CommonSetupProps {
  query?: string;
  settings?: Partial<Settings>;
  tokenFeatures?: Partial<TokenFeatures>;
  recents?: RecentItem[];
  searchItems?: (CollectionItem | SearchResult)[];
  isEE?: boolean;
  isAdmin?: boolean;
  databases?: Database[];
  metabotPermissions?: Partial<UserMetabotPermissions>;
  collections?: Collection[];
  initialRoute?: string;
  routePath?: string;
}

export const commonSetup = ({
  query,
  settings = {},
  tokenFeatures = {},
  recents = [recents_1, recents_2],
  searchItems = [model_1, model_2, dashboard],
  isEE,
  isAdmin = false,
  databases = [DATABASE],
  metabotPermissions,
  collections = [],
  initialRoute,
  routePath = "*",
}: CommonSetupProps = {}) => {
  setupDatabasesEndpoints(databases);
  setupUserMetabotPermissionsEndpoint(
    createMockUserMetabotPermissions(metabotPermissions),
  );
  setupSearchEndpoints(searchItems);
  setupRecentViewsEndpoints(recents);
  setupCollectionByIdEndpoint({
    collections: [
      createMockCollection({ id: "root", can_write: true }),
      ...collections,
    ],
  });
  const adminState = isAdmin
    ? createMockAdminState({
        app: createMockAdminAppState({
          paths: [
            {
              getName: () => "Permissions",
              path: "/admin/permissions",
              key: "permissions",
            },
            {
              getName: () => "Settings",
              path: "/admin/settings",
              key: "settings",
            },
            {
              getName: () => "AI",
              path: "/admin/metabot",
              key: "metabot",
            },
          ],
        }),
      })
    : createMockAdminState();

  const storeInitialState = createMockState({
    admin: adminState,
    settings: mockSettings({
      ...settings,
      "token-features": createMockTokenFeatures({
        ...TOKEN_FEATURES,
        ...tokenFeatures,
      }),
    }),
    currentUser: createMockUser({
      is_superuser: isAdmin,
      permissions: createMockUserPermissions({
        can_create_queries: true,
        can_create_native_queries: true,
      }),
    }),
  });

  if (isEE) {
    setupEnterprisePlugins();
  }

  return renderWithProviders(
    <>
      <Route
        path={routePath}
        element={<TestComponent q={query} isLoggedIn />}
      />
      {routePath !== "*" && <Route path="*" element={null} />}
    </>,
    {
      withKBar: true,
      withRouter: true,
      initialRoute,
      storeInitialState,
    },
  );
};
