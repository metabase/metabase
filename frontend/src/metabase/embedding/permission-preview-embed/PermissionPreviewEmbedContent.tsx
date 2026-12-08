import { Fragment, useEffect, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { SdkBreadcrumbsProvider } from "embedding-sdk-bundle/components/private/SdkBreadcrumbs";
import { SdkInternalNavigationProvider } from "embedding-sdk-bundle/components/private/SdkInternalNavigation/SdkInternalNavigationProvider";
import { useSdkInternalNavigationOptional } from "embedding-sdk-bundle/components/private/SdkInternalNavigation/context";
import { SdkQuestionDefaultView } from "embedding-sdk-bundle/components/private/SdkQuestionDefaultView";
import { CollectionBrowser } from "embedding-sdk-bundle/components/public/CollectionBrowser";
import { InteractiveQuestion } from "embedding-sdk-bundle/components/public/InteractiveQuestion";
import { InteractiveDashboard } from "embedding-sdk-bundle/components/public/dashboard";
import { useSdkBreadcrumbs } from "embedding-sdk-bundle/hooks/private/use-sdk-breadcrumb";
import type { MetabaseCollectionItem } from "embedding-sdk-bundle/types/collection";
import { Breadcrumb } from "metabase/common/components/Breadcrumb";
import { NotFound } from "metabase/common/components/ErrorPages";
import {
  ALL_COLLECTIONS_ITEM,
  NOT_FOUND_ITEM,
  parseItem,
} from "metabase/embedding/permission-preview/item";
import { Box, Button, Flex, Icon, Stack, Text } from "metabase/ui";

const DRILL_THROUGH_QUESTION_PROPS = { isSaveEnabled: false };

interface PermissionPreviewEmbedContentProps {
  initialItem: string;
  /** An item the server said doesn't exist: it shows as Metabase's "not found" page. */
  missingItem: string | null;
  onNavigate: (item: string) => void;
}

export function PermissionPreviewEmbedContent({
  initialItem,
  missingItem,
  onNavigate,
}: PermissionPreviewEmbedContentProps) {
  const initialPreviewItem = parseItem(initialItem);
  const initialCollectionId =
    initialPreviewItem?.type === "collection" ? initialPreviewItem.id : null;

  // An opened dashboard or question goes over the collection browser, which keeps its place
  const [openItem, setOpenItem] = useState<string | null>(
    initialCollectionId == null ? initialItem : null,
  );
  const [browserItem, setBrowserItem] = useState(
    initialCollectionId == null ? ALL_COLLECTIONS_ITEM : initialItem,
  );
  const shownItem = openItem ?? browserItem;

  useEffect(() => {
    onNavigate(shownItem);
  }, [shownItem, onNavigate]);

  function handleClick(clicked: Pick<MetabaseCollectionItem, "id" | "model">) {
    // The browser follows collections itself and reports where it went
    if (clicked.model !== "collection") {
      setOpenItem(getItemOfCollectionItem(clicked));
    }
  }

  if (openItem == null && browserItem === missingItem) {
    return <NotFound />;
  }

  return (
    <>
      {/* Kept mounted, so Back returns to the collection the item was opened from. Collapsed rather than
          `display: none`: the browser holds the SDK's first portal root, where the open item's tooltips go. */}
      <Box
        p={openItem == null ? "md" : 0}
        h={openItem == null ? "100vh" : 0}
        style={{ overflowY: openItem == null ? "auto" : "hidden" }}
      >
        <SdkBreadcrumbsProvider>
          <Stack gap="sm">
            <BrowserBreadcrumbs />
            <CollectionBrowser
              collectionId={initialCollectionId ?? "all"}
              onClick={handleClick}
            />
          </Stack>
          <BrowserLocation onChange={setBrowserItem} />
        </SdkBreadcrumbsProvider>
      </Box>
      {openItem != null && (
        <OpenItem
          item={openItem === missingItem ? NOT_FOUND_ITEM : openItem}
          onBack={() => setOpenItem(null)}
        />
      )}
    </>
  );
}

/** The trail of collections the browser went through, each going back to it. */
function BrowserBreadcrumbs() {
  const { breadcrumbs, navigateTo } = useSdkBreadcrumbs();

  return (
    <Flex align="center" gap="sm" data-testid="sdk-breadcrumbs">
      {breadcrumbs.map((breadcrumb, index) => (
        <Fragment key={`${breadcrumb.type}-${breadcrumb.id}`}>
          {index > 0 && (
            <Text fz="sm" fw="bold" c="text-secondary">
              /
            </Text>
          )}
          <Breadcrumb icon="folder" onClick={() => navigateTo(breadcrumb)}>
            {breadcrumb.name}
          </Breadcrumb>
        </Fragment>
      ))}
    </Flex>
  );
}

/** Reports the collection the browser is in, as the SDK's breadcrumbs track it. */
function BrowserLocation({ onChange }: { onChange: (item: string) => void }) {
  const { currentLocation } = useSdkBreadcrumbs();
  const item = match(currentLocation)
    .with({ type: "all-collections" }, () => ALL_COLLECTIONS_ITEM)
    .with({ type: "collection" }, ({ id }) => `collection/${id}`)
    .otherwise(() => null);

  useEffect(() => {
    if (item != null) {
      onChange(item);
    }
  }, [item, onChange]);

  return null;
}

/** The open dashboard or question, under a Back to collections button that matches the SDK's own back button. */
function OpenItem({ item, onBack }: { item: string; onBack: () => void }) {
  const isDashboard = parseItem(item)?.type === "dashboard";
  const content = (
    <Stack
      h="100vh"
      gap={0}
      // the Back to collections bar sits on the dashboard's own background; bg takes colour keys only
      style={
        isDashboard
          ? { backgroundColor: "var(--mb-color-bg-dashboard)" }
          : undefined
      }
    >
      <BackBar onBack={onBack} />
      <Box flex={1} mih={0}>
        <PreviewItem item={item} />
      </Box>
    </Stack>
  );

  if (!isDashboard) {
    return content;
  }

  // The dashboard reuses this provider as its own, so BackBar can tell when a card is drilled.
  return (
    <SdkInternalNavigationProvider
      style={{ height: "100vh" }}
      dashboardProps={{ withDownloads: true }}
      drillThroughQuestionProps={DRILL_THROUGH_QUESTION_PROPS}
    >
      {content}
    </SdkInternalNavigationProvider>
  );
}

/** Hidden once a dashboard card is drilled: the dashboard then shows the SDK's own Back to {dashboard} button. */
function BackBar({ onBack }: { onBack: () => void }) {
  const navigation = useSdkInternalNavigationOptional();

  if (navigation?.canGoBack) {
    return null;
  }

  return (
    <Stack align="flex-start" p="lg">
      <Button
        variant="transparent"
        size="compact-md"
        leftSection={<Icon name="chevronleft" />}
        onClick={onBack}
      >
        {t`Back to collections`}
      </Button>
    </Stack>
  );
}

function PreviewItem({ item }: { item: string }) {
  return match(parseItem(item))
    .with({ type: "dashboard" }, ({ id }) => (
      <InteractiveDashboard
        dashboardId={id}
        withDownloads
        style={{ height: "100%" }}
        drillThroughQuestionProps={DRILL_THROUGH_QUESTION_PROPS}
      />
    ))
    .with({ type: "question" }, ({ id }) => <PreviewQuestion questionId={id} />)
    .otherwise(() => <NotFound />);
}

function PreviewQuestion({ questionId }: { questionId: number }) {
  return (
    <Box h="100%" px="md">
      <InteractiveQuestion
        questionId={questionId}
        height="100%"
        withDownloads
        isSaveEnabled={false}
      >
        {/* The default layout shows the SQL parameters only to guest embeds, so add them above it. */}
        <Stack h="100%" gap={0}>
          <Box px="lg">
            <InteractiveQuestion.SqlParametersList />
          </Box>
          <SdkQuestionDefaultView height="100%" withChartTypeSelector />
        </Stack>
      </InteractiveQuestion>
    </Box>
  );
}

function getItemOfCollectionItem({
  id,
  model,
}: Pick<MetabaseCollectionItem, "id" | "model">) {
  const type = model === "dashboard" ? "dashboard" : "question";

  return `${type}/${id}`;
}
