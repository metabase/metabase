import { useMemo, useState } from "react";
import { useMount } from "react-use";
import { P, match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";

import { QuestionTitleLockContext } from "embedding-sdk-bundle/components/private/EditableQuestionTitle";
import { withPublicComponentWrapper } from "embedding-sdk-bundle/components/private/PublicComponentWrapper";
import {
  SdkBreadcrumbs,
  SdkBreadcrumbsProvider,
} from "embedding-sdk-bundle/components/private/SdkBreadcrumbs";
import { SdkInternalNavigationProvider } from "embedding-sdk-bundle/components/private/SdkInternalNavigation/SdkInternalNavigationProvider";
import { useSdkInternalNavigation } from "embedding-sdk-bundle/components/private/SdkInternalNavigation/context";
import { CollectionBrowser } from "embedding-sdk-bundle/components/public/CollectionBrowser";
import { CreateDashboardModal } from "embedding-sdk-bundle/components/public/CreateDashboardModal";
import { InteractiveQuestion } from "embedding-sdk-bundle/components/public/InteractiveQuestion";
import {
  EditableDashboard,
  InteractiveDashboard,
} from "embedding-sdk-bundle/components/public/dashboard";
import { useCollectionData } from "embedding-sdk-bundle/hooks/private/use-collection-data";
import { useSdkBreadcrumbs } from "embedding-sdk-bundle/hooks/private/use-sdk-breadcrumb";
import type { SdkBrowserCollectionId } from "embedding-sdk-bundle/types";
import type { SdkBreadcrumbItemType } from "embedding-sdk-bundle/types/breadcrumb";
import { Box, Button, Group, Stack } from "metabase/ui";

import type { SdkIframeEmbedSettings } from "../types/embed";

interface MetabaseBrowserProps {
  settings: SdkIframeEmbedSettings & {
    componentName: "metabase-browser";
  };
}

type MetabaseBrowserView =
  | { type: "collection"; id: SdkBrowserCollectionId }
  | { type: "dashboard"; id: number | string }
  | { type: "question" | "metric" | "model"; id: number | string }
  | { type: "new-question" }
  | { type: "create-dashboard" };

type EntityBreadcrumbType = Exclude<SdkBreadcrumbItemType, "all-collections">;

const BREADCRUMB_HEIGHT = "3.5rem";

function MetabaseBrowserContent({ settings }: MetabaseBrowserProps) {
  const navigationContext = useSdkInternalNavigation();
  const { initialCollection } = settings;

  const isReadOnly = settings.readOnly ?? true;

  const { breadcrumbs, reportLocation } = useSdkBreadcrumbs();

  const { canWrite: canWriteToInitialCollection } =
    useCollectionData(initialCollection);

  const [currentView, setCurrentView] = useState<MetabaseBrowserView>({
    type: "collection",
    id: initialCollection,
  });

  const [newQuestionKey, setNewQuestionKey] = useState(0);

  useMount(() => {
    if (navigationContext.stack.length === 0) {
      // Populate the initial entry of the stack when this is the root/starting point
      navigationContext.push({ type: "metabase-browser", virtual: false });
    }
  });

  const hasNavigatedAway = useMemo(() => {
    // If we've opened a dashboard and we navigate away with drills/SdkNavigationProvider, we need to unmount the dashboard.
    // Otherwise if we navigate to another dashboard we'll have two dashboards trying to access the same Redux state.
    return navigationContext.stack.some(
      (entry) => entry.type !== "metabase-browser" && !entry.virtual,
    );
  }, [navigationContext.stack]);

  // Use the last collection in the breadcrumb as the target for saving new questions.
  // The virtual "all-collections" root has its own breadcrumb type, so it's excluded here.
  const targetCollection = useMemo(() => {
    const collectionBreadcrumbs = breadcrumbs.filter(
      (item) => item.type === "collection",
    );

    const lastCollectionItem = _.last(collectionBreadcrumbs);

    if (lastCollectionItem) {
      return lastCollectionItem.id;
    }

    return initialCollection === "all" ? undefined : initialCollection;
  }, [breadcrumbs, initialCollection]);

  const viewContent = hasNavigatedAway
    ? null
    : match(currentView)
        .with({ type: "new-question" }, () => (
          <Box px="xxl" h="100%">
            <InteractiveQuestion
              key={newQuestionKey}
              questionId="new"
              height="100%"
              withDownloads
              isSaveEnabled={!isReadOnly}
              entityTypes={settings.dataPickerEntityTypes}
              initialCollection={targetCollection}
            />
          </Box>
        ))
        .with({ type: "create-dashboard" }, () => (
          <CreateDashboardModal
            onCreate={(dashboard) => {
              // Update the breadcrumbs to reflect the collection where the dashboard was saved
              if (dashboard.collection) {
                reportLocation({
                  type: "collection",
                  id: dashboard.collection.id,
                  name: dashboard.collection.name,
                });
              }

              // On the next tick, update the current view.
              // This is needed for when we create new collections.
              setTimeout(() => {
                setCurrentView({ type: "dashboard", id: dashboard.id });
              }, 0);
            }}
            onClose={() =>
              setCurrentView({
                type: "collection",
                id: targetCollection ?? "all",
              })
            }
            initialCollectionId={targetCollection}
          />
        ))
        .with({ type: "dashboard", id: P.nonNullable }, ({ id }) => {
          const dashboardView = isReadOnly ? (
            <InteractiveDashboard
              dashboardId={id}
              withDownloads
              style={{ height: "100%" }}
              drillThroughQuestionProps={{ isSaveEnabled: false }}
              enableEntityNavigation={settings.enableEntityNavigation}
            />
          ) : (
            <EditableDashboard
              withCardTitle
              dashboardId={id}
              style={{ height: "100%" }}
              enableEntityNavigation={settings.enableEntityNavigation}
            />
          );

          // The overflow-scroll is needed otherwise the editable
          // dashboard header gets scrolled out of view.
          return (
            <Group h="100%" style={{ overflowY: "scroll" }}>
              {dashboardView}
            </Group>
          );
        })
        .with(
          { type: P.union("question", "metric", "model"), id: P.nonNullable },
          ({ id }) => (
            <Box px="xxl" h="100%">
              <InteractiveQuestion
                questionId={id}
                height="100%"
                withDownloads
                isSaveEnabled={!isReadOnly}
                targetCollection={targetCollection}
              />
            </Box>
          ),
        )
        .with({ type: "collection" }, (view) => (
          <Box px="xxl" pt="xl" style={{ overflowY: "auto" }}>
            <CollectionBrowser
              collectionId={view.id}
              visibleColumns={settings.collectionVisibleColumns}
              visibleEntityTypes={settings.collectionEntityTypes}
              showDashboardQuestions={settings.collectionShowDashboardQuestions}
              pageSize={settings.collectionPageSize}
              onClick={(item) => {
                const type = match<string, EntityBreadcrumbType>(item.model)
                  .with("card", () => "question")
                  .with("dataset", () => "model")
                  // A collection item is never the virtual "all collections" root.
                  .otherwise((model) => model as EntityBreadcrumbType);

                setCurrentView({ type, id: item.id });

                if (type !== "collection") {
                  // If we're navigating to something other than a collection, we need to keep the navigation stack updated
                  // to make the back button work correctly
                  navigationContext.push({
                    type: match(type)
                      .with("dashboard", () => "dashboard" as const)
                      .with(
                        "question",
                        "metric",
                        "model",
                        () => "question" as const,
                      )
                      .exhaustive(),
                    virtual: true,
                    id: item.id,
                    name: item.name,
                  });
                }
              }}
            />
          </Box>
        ))
        .otherwise(() => null);

  const handleNewQuestion = () => {
    setCurrentView({ type: "new-question" });
    reportLocation({ type: "question", id: "new", name: "New question" });
  };

  // Only show "New question" button if user has write access and it's enabled
  const showNewQuestionButton =
    (settings.withNewQuestion ?? true) && canWriteToInitialCollection;

  // Only show "New dashboard" button if not read-only and user has write access
  const showNewDashboardButton =
    !isReadOnly &&
    (settings.withNewDashboard ?? true) &&
    canWriteToInitialCollection;

  return (
    <Stack pos="relative" h="100%">
      <Box pos="absolute" top={0} left={0} w="100%">
        {/* Fixes the height to avoid layout shift when hiding buttons */}
        <Group
          justify="space-between"
          align="flex-start"
          gap="sm"
          h={BREADCRUMB_HEIGHT}
          px="xxl"
          py="xl"
          w="100%"
        >
          <Group>
            <SdkBreadcrumbs
              onBreadcrumbClick={(item) => {
                if (
                  item.type === "collection" ||
                  item.type === "all-collections"
                ) {
                  setCurrentView({ type: "collection", id: item.id });

                  // If we selected a collection, we go back to the browser component, we need to clear the stack
                  // metabase-browser is always at index 0, so we can pop length-1 times
                  const count = navigationContext.stack.length - 1;
                  for (let i = 0; i < count; i++) {
                    navigationContext.pop();
                  }
                } else if (item.type === "question" && item.id === "new") {
                  // EMB-1118 / EMB-1610: bump key to remount
                  // InteractiveQuestion so the editor reopens fresh after
                  // Visualize, with no stale queryResults.
                  setNewQuestionKey((previousKey) => previousKey + 1);
                  setCurrentView({ type: "new-question" });
                }
              }}
            />
          </Group>

          {currentView.type === "collection" && (
            <Group gap="sm">
              {showNewQuestionButton && (
                <Button justify="center" onClick={handleNewQuestion}>
                  {t`New question`}
                </Button>
              )}

              {showNewDashboardButton && (
                <Button
                  justify="center"
                  onClick={() => setCurrentView({ type: "create-dashboard" })}
                >
                  {t`New dashboard`}
                </Button>
              )}
            </Group>
          )}
        </Group>
      </Box>

      <Stack mt={BREADCRUMB_HEIGHT} h="100%" style={{ overflowY: "hidden" }}>
        {viewContent}
      </Stack>
    </Stack>
  );
}

const MetabaseBrowserInner = ({ settings }: MetabaseBrowserProps) => (
  // Question titles can be edited only with read-only="false"
  <QuestionTitleLockContext.Provider
    value={
      (settings.readOnly ?? true) || settings.isQuestionTitleEditable === false
    }
  >
    <SdkInternalNavigationProvider
      keepChildrenMounted
      // Needed so dashboards and questions opened via click behavior can scroll
      style={{ height: "100%" }}
    >
      {/*  re-mount breadcrumbs when initial collection changes */}
      <SdkBreadcrumbsProvider key={settings.initialCollection}>
        <MetabaseBrowserContent settings={settings} />
      </SdkBreadcrumbsProvider>
    </SdkInternalNavigationProvider>
  </QuestionTitleLockContext.Provider>
);

export const MetabaseBrowser = withPublicComponentWrapper(
  MetabaseBrowserInner,
  { supportsGuestEmbed: false },
);
