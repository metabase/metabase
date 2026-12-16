/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { useState } from "react";
import { t } from "ttag";

import DataStudioLogo from "assets/img/data-studio-logo.svg";
import { useHasTokenFeature } from "metabase/common/hooks";
import {
  canAccessDataModel as canAccessDataModelSelector,
  getUserIsAdmin,
  useUserKeyValue,
} from "metabase/current-user";
import { useDataStudioSettings } from "metabase/data-studio/settings/hooks/use-data-studio-settings";
import { AreaLayout } from "metabase/nav/components/AreaLayout";
import { AreaLayoutTab } from "metabase/nav/components/AreaLayoutTab";
import { AreaLayoutTabGroup } from "metabase/nav/components/AreaLayoutTabGroup";
import {
  PLUGIN_DATA_APPS,
  PLUGIN_DATA_TESTING,
  PLUGIN_REMOTE_SYNC,
} from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { Outlet, useLocation } from "metabase/router";
import { useSetting } from "metabase/settings";
import { canAccessTransforms as canAccessTransformsSelector } from "metabase/transforms/selectors";
import * as Urls from "metabase/urls";

import { getCurrentTab } from "./utils";

export function DataStudioLayout() {
  const {
    value: _isNavbarOpened,
    setValue: setIsNavbarOpened,
    isLoading: isLoadingNavbarKey,
  } = useUserKeyValue({
    namespace: "data_studio",
    key: "isNavbarOpened",
  });
  const isNavbarOpened = _isNavbarOpened !== false;

  const { pathname } = useLocation();
  const canAccessDataModel = useSelector(canAccessDataModelSelector);
  const canAccessTransforms = useSelector(canAccessTransformsSelector);
  const isAdmin = useSelector(getUserIsAdmin);
  const [isRemoteSyncSettingsOpen, setIsRemoteSyncSettingsOpen] =
    useState(false);

  const hasLibraryFeature = useHasTokenFeature("library");
  const hasDependenciesFeature = useHasTokenFeature("dependencies");
  const hasSchemaViewerFeature = useHasTokenFeature("schema-viewer");
  const hasRemoteSyncFeature = useHasTokenFeature("remote_sync");

  const isTransformsSetupComplete = useSetting("transforms-setup-complete");
  const areTransformsEnabled = useSetting("transforms-enabled");

  const canUseTransforms = canAccessTransforms && areTransformsEnabled;
  // if transform setup isn't complete, we still show transforms - that's where the upsell/enable pages are
  const shouldShowTransforms = canUseTransforms || !isTransformsSetupComplete;

  const settings = useDataStudioSettings();
  const currentTab = getCurrentTab(pathname);

  const upperNav = (
    <>
      <AreaLayoutTab
        label={t`Guide`}
        icon="book_open"
        to={Urls.dataStudioGuide()}
        isSelected={currentTab === "guide"}
        showLabel={isNavbarOpened}
      />

      <AreaLayoutTabGroup label={t`Data`} showLabel={isNavbarOpened}>
        {canAccessDataModel && (
          <AreaLayoutTab
            label={t`Connected data`}
            icon="database"
            to={Urls.dataStudioData()}
            isSelected={currentTab === "data"}
            showLabel={isNavbarOpened}
          />
        )}
        {shouldShowTransforms && (
          <AreaLayoutTab
            label={t`Data transformation`}
            icon="transform"
            to={Urls.transformList()}
            isSelected={currentTab === "transforms"}
            showLabel={isNavbarOpened}
          />
        )}
      </AreaLayoutTabGroup>

      <AreaLayoutTabGroup label={t`Library`} showLabel={isNavbarOpened}>
        <AreaLayoutTab
          label={t`Semantic layer`}
          icon="repository"
          to={Urls.dataStudioLibrary()}
          isSelected={currentTab === "library"}
          showLabel={isNavbarOpened}
          isGated={!hasLibraryFeature}
        />
        <AreaLayoutTab
          label={t`SQL snippets`}
          icon="snippet"
          to={Urls.dataStudioSnippets()}
          isSelected={currentTab === "snippets"}
          showLabel={isNavbarOpened}
        />
        <AreaLayoutTab
          label={t`Data actions`}
          icon="bolt"
          to={Urls.dataStudioActions()}
          isSelected={currentTab === "actions"}
          showLabel={isNavbarOpened}
        />
        {isAdmin && (
          <AreaLayoutTab
            label={t`Data apps`}
            icon="app"
            to={Urls.dataStudioDataApps()}
            isSelected={currentTab === "data-apps"}
            showLabel={isNavbarOpened}
            isGated={!PLUGIN_DATA_APPS.isEnabled}
          />
        )}
        <AreaLayoutTab
          label={t`Glossary`}
          icon="glossary"
          to={Urls.dataStudioGlossary()}
          isSelected={currentTab === "glossary"}
          showLabel={isNavbarOpened}
        />
      </AreaLayoutTabGroup>

      <AreaLayoutTabGroup label={t`Tools`} showLabel={isNavbarOpened}>
        <AreaLayoutTab
          label={t`Schema viewer`}
          icon="network"
          to={Urls.dataStudioSchemaViewer()}
          isSelected={currentTab === "schema-viewer"}
          showLabel={isNavbarOpened}
          isGated={!hasSchemaViewerFeature}
        />
        <AreaLayoutTab
          label={t`Dependency graph`}
          icon="dependencies"
          to={Urls.dependencyGraph()}
          isSelected={currentTab === "dependencies"}
          showLabel={isNavbarOpened}
          isGated={!hasDependenciesFeature}
        />
        {PLUGIN_DATA_TESTING.isEnabled && (
          <AreaLayoutTab
            label={t`Test suites`}
            icon="test_tube"
            to={Urls.dataStudioTestSuites()}
            isSelected={currentTab === "test-suites"}
            showLabel={isNavbarOpened}
          />
        )}
        {PLUGIN_DATA_TESTING.isEnabled && (
          <AreaLayoutTab
            label={t`Test fixtures`}
            icon="table2"
            to={Urls.dataStudioTestFixtures()}
            isSelected={currentTab === "test-fixtures"}
            showLabel={isNavbarOpened}
          />
        )}
      </AreaLayoutTabGroup>
    </>
  );

  const lowerNav = (
    <>
      {hasRemoteSyncFeature ? (
        <>
          <PLUGIN_REMOTE_SYNC.SetupMenuItem
            isNavbarOpened={isNavbarOpened}
            onClick={() => setIsRemoteSyncSettingsOpen(true)}
          />
          <PLUGIN_REMOTE_SYNC.WorktreesNavItem
            isNavbarOpened={isNavbarOpened}
            isSelected={currentTab === "worktrees"}
          />
          <PLUGIN_REMOTE_SYNC.SettingsModal
            opened={isRemoteSyncSettingsOpen}
            onClose={() => setIsRemoteSyncSettingsOpen(false)}
          />
        </>
      ) : (
        <AreaLayoutTab
          label={t`Git integration`}
          icon="git_branch"
          to={Urls.dataStudioGitSync()}
          isSelected={currentTab === "git-sync"}
          showLabel={isNavbarOpened}
          isGated
        />
      )}
      {settings.length > 0 && (
        <AreaLayoutTab
          label={t`Settings`}
          icon="gear"
          to={Urls.dataStudioSettings()}
          isSelected={currentTab === "settings"}
          showLabel={isNavbarOpened}
        />
      )}
    </>
  );

  return (
    <AreaLayout
      logo={
        <img
          alt={t`Data Studio Logo`}
          src={DataStudioLogo}
          width={32}
          height={32}
          style={{ display: "block" }}
        />
      }
      testId="data-studio-nav"
      isLoading={isLoadingNavbarKey}
      isNavbarOpened={isNavbarOpened}
      onNavbarToggle={setIsNavbarOpened}
      headerControls={<PLUGIN_REMOTE_SYNC.AppBarControls />}
      upperNav={upperNav}
      lowerNav={lowerNav}
    >
      <Outlet />
    </AreaLayout>
  );
}
