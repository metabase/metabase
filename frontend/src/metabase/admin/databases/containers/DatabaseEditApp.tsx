import { type ComponentType, useEffect, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import {
  skipToken,
  useGetDatabaseAnonymousReachQuery,
  useGetDatabaseQuery,
  useGetDatabaseSettingsAvailableQuery,
  useListDatabasesQuery,
  useListEnginesQuery,
  useListTransformsQuery,
  useListUserAttributesQuery,
} from "metabase/api";
import { Breadcrumbs } from "metabase/common/components/Breadcrumbs";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { GenericError } from "metabase/common/components/ErrorPages";
import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { canShowDbRouting } from "metabase/common/utils/database";
import CS from "metabase/css/core/index.css";
import { getUserIsAdmin } from "metabase/current-user";
import { ReturnToSetupGuideModal } from "metabase/embedding/components/ReturnToSetupGuideModal";
import { RETURN_TO_SETUP_GUIDE_PARAM } from "metabase/embedding/constants";
import { usePageTitle } from "metabase/hooks/use-page-title";
import {
  PLUGIN_DATABASE_REPLICATION,
  PLUGIN_DB_ROUTING,
  PLUGIN_REMOTE_SYNC,
  PLUGIN_TABLE_EDITING,
  PLUGIN_WORKSPACES,
  PLUGIN_WRITABLE_CONNECTION,
} from "metabase/plugins";
import { connect, useSelector } from "metabase/redux";
import { Outlet, useParams } from "metabase/router";
import { useSetting } from "metabase/settings";
import { Box, Divider, Flex } from "metabase/ui";
import { isSameOrSiteUrlOrigin } from "metabase/utils/dom";
import type { DatabaseId, Database as DatabaseType } from "metabase-types/api";

import { DatabaseConnectionInfoSection } from "../components/DatabaseConnectionInfoSection";
import { DatabaseDangerZoneSection } from "../components/DatabaseDangerZoneSection";
import { DatabaseDataActionsSection } from "../components/DatabaseDataActionsSection";
import { DatabaseModelPersistenceSection } from "../components/DatabaseModelPersistenceSection";
import { ExistingDatabaseHeader } from "../components/ExistingDatabaseHeader";
import { deleteDatabase, updateDatabase } from "../database";

interface DatabaseEditAppProps {
  updateDatabase: (
    database: { id: DatabaseId } & Partial<DatabaseType>,
  ) => Promise<void>;
  deleteDatabase: (databaseId: DatabaseId) => Promise<void>;
}

const mapDispatchToProps = {
  updateDatabase,
  deleteDatabase,
};

function DatabaseEditAppInner(props: DatabaseEditAppProps) {
  const params = useParams();
  const databaseId = parseInt(params.databaseId ?? "", 10);

  // The key keeps the data of one database off the page of another.
  return (
    <DatabaseEditAppBody key={databaseId} databaseId={databaseId} {...props} />
  );
}

type DatabaseEditAppBodyProps = DatabaseEditAppProps & {
  databaseId: DatabaseId;
};

function DatabaseEditAppBody({
  databaseId,
  updateDatabase,
  deleteDatabase,
}: DatabaseEditAppBodyProps) {
  const isAdmin = useSelector(getUserIsAdmin);
  const isModelPersistenceEnabled = useSetting("persisted-models-enabled");

  // The param carries where the guide was opened from. Older links carry the
  // literal "true", which falls back to the default guide path.
  const returnToSetupGuide = new URLSearchParams(window.location.search).get(
    RETURN_TO_SETUP_GUIDE_PARAM,
  );
  const fromEmbeddingSetupGuide = returnToSetupGuide != null;
  // Checked the way `useSetupGuideReturnPath` checks the same param: the value
  // comes from the URL and is navigated to.
  const setupGuideOrigin =
    returnToSetupGuide &&
    returnToSetupGuide !== "true" &&
    isSameOrSiteUrlOrigin(returnToSetupGuide)
      ? returnToSetupGuide
      : undefined;

  const [showReturnModal, setShowReturnModal] = useState(false);
  const [pollingInterval, setPollingInterval] = useState<number>();
  const databaseQuery = useGetDatabaseQuery(
    { id: databaseId },
    { pollingInterval },
  );
  const database = databaseQuery.currentData;
  const settingsAvailableQuery =
    useGetDatabaseSettingsAvailableQuery(databaseId);
  const enginesQuery = useListEnginesQuery();

  const showsRouting =
    PLUGIN_DB_ROUTING.isEnabled &&
    database != null &&
    !database.is_stub &&
    canShowDbRouting(database);
  const destinationDatabasesQuery = useListDatabasesQuery(
    showsRouting ? { router_database_id: databaseId } : skipToken,
  );
  // Only an admin can change routing, and these endpoints reject anyone else.
  const canChangeRouting = showsRouting && isAdmin;
  const userAttributesQuery = useListUserAttributesQuery(
    canChangeRouting ? undefined : skipToken,
  );
  const anonymousReachQuery = useGetDatabaseAnonymousReachQuery(
    canChangeRouting ? databaseId : skipToken,
  );
  const transformsQuery = useListTransformsQuery(
    canChangeRouting ? { "database-id": databaseId } : skipToken,
  );

  const isLoading =
    databaseQuery.isLoading ||
    settingsAvailableQuery.isLoading ||
    enginesQuery.isLoading ||
    destinationDatabasesQuery.isLoading ||
    userAttributesQuery.isLoading ||
    anonymousReachQuery.isLoading ||
    transformsQuery.isLoading;
  // A failed list of transforms is not a failure of the page: the request is
  // rejected while transforms are off. Neither are failed engines: not every
  // user who manages the database can read them, and they only add texts
  // about the driver. Nor are failed user attributes: the request is rejected
  // without the sandboxes feature.
  const error =
    databaseQuery.error ??
    settingsAvailableQuery.error ??
    destinationDatabasesQuery.error ??
    anonymousReachQuery.error;

  useEffect(
    function pollDatabaseWhileSyncing() {
      const isSyncing = database?.initial_sync_status === "incomplete";
      setPollingInterval(isSyncing ? 2000 : undefined);

      if (
        fromEmbeddingSetupGuide &&
        database?.initial_sync_status === "complete"
      ) {
        setShowReturnModal(true);
      }
    },
    [database?.initial_sync_status, fromEmbeddingSetupGuide],
  );

  const crumbs = _.compact([
    [t`Databases`, "/admin/databases"],
    database?.name && [database?.name],
  ]);

  usePageTitle(database?.name || "");

  PLUGIN_DB_ROUTING.useRedirectDestinationDatabase(database);

  return (
    <>
      {/* Unjustified type cast. FIXME */}
      <ErrorBoundary errorComponent={GenericError as ComponentType}>
        <Box w="100%" maw="64.25rem" mx="auto" px="2rem">
          <Breadcrumbs className={CS.py4} crumbs={crumbs} />

          <DelayedLoadingAndErrorWrapper loading={isLoading} error={error}>
            {database && (
              <>
                <ExistingDatabaseHeader
                  database={database}
                  engines={enginesQuery.data ?? {}}
                />

                <Divider mb={{ base: "1.5rem", sm: "3.25rem" }} />

                <Flex
                  direction="column"
                  gap={{ base: "2rem", sm: "5.5rem" }}
                  pb={{ base: "3rem", sm: "5.5rem" }}
                >
                  <DatabaseConnectionInfoSection database={database} />

                  {!database.is_stub && (
                    <>
                      <PLUGIN_WRITABLE_CONNECTION.WritableConnectionInfoSection
                        database={database}
                      />

                      <PLUGIN_DATABASE_REPLICATION.DatabaseReplicationSection
                        database={database}
                      />

                      <PLUGIN_TABLE_EDITING.AdminDatabaseTableEditingSection
                        database={database}
                        settingsAvailable={
                          settingsAvailableQuery.data?.settings
                        }
                        updateDatabase={updateDatabase}
                      />

                      <PLUGIN_WORKSPACES.WorkspaceDatabaseSection
                        database={database}
                        settingsAvailable={
                          settingsAvailableQuery.data?.settings
                        }
                        updateDatabase={updateDatabase}
                      />

                      <PLUGIN_REMOTE_SYNC.DatabaseSection
                        database={database}
                        settingsAvailable={
                          settingsAvailableQuery.data?.settings
                        }
                        updateDatabase={updateDatabase}
                      />

                      <DatabaseDataActionsSection
                        database={database}
                        updateDatabase={updateDatabase}
                      />

                      <DatabaseModelPersistenceSection
                        database={database}
                        isModelPersistenceEnabled={isModelPersistenceEnabled}
                      />

                      <PLUGIN_DB_ROUTING.DatabaseRoutingSection
                        database={database}
                        engines={enginesQuery.data ?? {}}
                        destinationDatabases={
                          destinationDatabasesQuery.data?.data ?? []
                        }
                        userAttributes={userAttributesQuery.data}
                        transforms={transformsQuery.data}
                        anonymousReach={anonymousReachQuery.data}
                      />
                    </>
                  )}

                  <DatabaseDangerZoneSection
                    isAdmin={isAdmin}
                    database={database}
                    deleteDatabase={deleteDatabase}
                  />
                </Flex>
              </>
            )}
          </DelayedLoadingAndErrorWrapper>
        </Box>
      </ErrorBoundary>
      <Outlet />
      {fromEmbeddingSetupGuide && (
        <ReturnToSetupGuideModal
          opened={showReturnModal}
          onClose={() => setShowReturnModal(false)}
          title={t`Database connected!`}
          message={t`Your database has been added and synced. Return to the setup guide to continue.`}
          returnTo={setupGuideOrigin}
        />
      )}
    </>
  );
}

// Dropping the `withRouter` HOC left a single `connect`, which surfaced a
// pre-existing prop mismatch the old two-HOC `compose` hid (the dispatch thunks
// want a full `DatabaseData`, the sections pass a partial). Widen to keep the
// original loose behavior without introducing `any`.
const DatabaseEditAppComponent = DatabaseEditAppInner as ComponentType;

export const DatabaseEditApp = connect(
  undefined,
  mapDispatchToProps,
)(DatabaseEditAppComponent);
