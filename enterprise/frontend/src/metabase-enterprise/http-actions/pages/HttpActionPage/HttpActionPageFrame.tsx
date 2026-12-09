import { type ReactNode, useMemo } from "react";
import { t } from "ttag";

import type { PillTab } from "metabase/common/components/PillTabNavigation";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { Navigate } from "metabase/router";
import { Alert, Card, Icon } from "metabase/ui";
import * as Urls from "metabase/urls";
import { DataAppItemHeader } from "metabase-enterprise/data-apps/data-studio/components/DataAppItemHeader";
import type { DataApp, HttpAction } from "metabase-types/api";

import { ManagedInGitBanner } from "../../components/ManagedInGitBanner";
import { HTTP_ACTION_ICON_NAME } from "../../utils";

import {
  type HttpActionPageTab,
  getHttpActionPageTab,
  getHttpActionPageTabLabel,
  getHttpActionPageTabUrl,
} from "./tabs";

/** The tabs a page renders itself; the frame adds Dependencies. */
type HttpActionPageOwnTab = Exclude<HttpActionPageTab, "dependencies">;

type HttpActionPageFrameProps = {
  app: DataApp;
  action: HttpAction;
  /** The tabs `children` renders, Definition first; Dependencies follows, with the feature. */
  tabs: readonly HttpActionPageOwnTab[];
  /** The URL's `:tab` segment. */
  tabSegment: string | undefined;
  children: (tab: HttpActionPageOwnTab) => ReactNode;
};

/**
 * The page of an app's action around the tab `tabSegment` names: the header, banners, and the Dependencies tab, which shows
 * the action in the dependency graph. Another segment redirects to the Definition tab.
 */
export function HttpActionPageFrame({
  app,
  action,
  tabs: pageTabs,
  tabSegment,
  children,
}: HttpActionPageFrameProps) {
  usePageTitle(action.name);
  const tabs = useMemo(
    (): HttpActionPageTab[] =>
      PLUGIN_DEPENDENCIES.isEnabled
        ? [...pageTabs, "dependencies"]
        : [...pageTabs],
    [pageTabs],
  );

  const tab = getHttpActionPageTab(tabSegment, tabs);
  if (tab === undefined) {
    return (
      <Navigate
        to={getHttpActionPageTabUrl(app, action.id, "definition")}
        replace
      />
    );
  }

  const pillTabs = tabs.map(
    (other): PillTab => ({
      label: getHttpActionPageTabLabel(other),
      to: getHttpActionPageTabUrl(app, action.id, other),
    }),
  );

  return (
    <PageContainer data-testid="http-action-page" gap="xl">
      <DataAppItemHeader
        app={app}
        name={action.name}
        icon={HTTP_ACTION_ICON_NAME}
        sectionName={t`Actions`}
        sectionUrl={Urls.dataStudioDataAppActions(app.slug)}
        tabs={pillTabs}
        data-testid="http-action-header"
      />
      <ManagedInGitBanner>
        {t`This HTTP action is defined in the synced repository. Change it there.`}
      </ManagedInGitBanner>
      {action.archived && (
        <Alert
          variant="light"
          color="warning"
          icon={<Icon name="archive" />}
          title={t`This HTTP action is archived`}
          flex="none"
        >
          {t`Apps can't run it until it's restored.`}
        </Alert>
      )}
      {tab === "dependencies" ? (
        <PLUGIN_DEPENDENCIES.DependencyGraphPageContext.Provider
          value={{
            baseUrl: getHttpActionPageTabUrl(app, action.id, "dependencies"),
            defaultEntry: { id: action.id, type: "action" },
          }}
        >
          <Card p={0} withBorder flex={1}>
            <PLUGIN_DEPENDENCIES.DependencyGraphPage />
          </Card>
        </PLUGIN_DEPENDENCIES.DependencyGraphPageContext.Provider>
      ) : (
        children(tab)
      )}
    </PageContainer>
  );
}
