import { useRef, useState } from "react";
import { t } from "ttag";

// eslint-disable-next-line boundaries/element-types -- PROTOTYPE: to ship this, the caching policy's parts come from the caching plugin
import { useCacheConfigs } from "metabase/admin/performance/hooks/useCacheConfigs";
// eslint-disable-next-line boundaries/element-types -- PROTOTYPE: to ship this, the caching policy's parts come from the caching plugin
import { useInvalidateTarget } from "metabase/admin/performance/hooks/useInvalidateTarget";
import {
  getLabelString,
  getShortStrategyLabel,
  isValidStrategyName,
  // eslint-disable-next-line boundaries/element-types -- PROTOTYPE: to ship this, the caching policy's parts come from the caching plugin
} from "metabase/admin/performance/utils";
import { defaultCron } from "metabase/common/components/Schedule/cron";
import { ToolbarButton } from "metabase/common/components/ToolbarButton";
import { useConfirmation } from "metabase/common/hooks/use-confirmation";
import { useToast } from "metabase/common/hooks/use-toast";
import {
  applyDraftParameterValues,
  setDashboardAttributes,
} from "metabase/dashboard/actions";
import { getDashboard } from "metabase/dashboard/selectors";
import { PLUGIN_CACHING, defaultMinDurationMs } from "metabase/plugins";
import { useDispatch, useSelector } from "metabase/redux";
import type { StoreDashboard } from "metabase/redux/store";
import {
  ActionIcon,
  Box,
  Icon,
  Loader,
  Popover,
  Switch,
  Text,
  UnstyledButton,
} from "metabase/ui";
import type { CacheStrategy, CacheStrategyType } from "metabase-types/api";
import { CacheDurationUnit } from "metabase-types/api";

import S from "./DashboardSettingsMenu.module.css";
import { useFullWidth } from "./use-full-width";

/**
 * PROTOTYPE (Version D): the "…" menu at the right end of the toolbar of a dashboard that is
 * being edited, with the dashboard's settings. Like every other edit, they are applied by "Save"
 * and dropped by "Cancel". Only clearing the cache happens right away, once it is confirmed.
 * Figma: "Replace the visualizer", nodes 257:3103 and 257:4046.
 */
export function DashboardSettingsMenu() {
  const [isOpen, setIsOpen] = useState(false);
  const dashboard = useSelector(getDashboard);
  // kept outside the menu, which closes when the confirmation opens
  const { confirmClearCache, confirmationModal } = useClearCache(dashboard);
  if (!dashboard) {
    return null;
  }
  return (
    <>
      <Popover
        opened={isOpen}
        position="bottom-end"
        width={320}
        offset={{ mainAxis: 8, crossAxis: 8 }}
        radius="md"
        shadow="sm_outline"
        trapFocus
        onChange={setIsOpen}
      >
        <Popover.Target>
          {/* the box is what the menu is placed against: it takes the target's ref and props */}
          <Box>
            <ToolbarButton
              className={S.Target}
              icon="ellipsis"
              aria-label={t`Dashboard settings`}
              // the tooltip would cover the open menu
              tooltipLabel={isOpen ? undefined : t`Dashboard settings`}
              onClick={() => setIsOpen(!isOpen)}
            />
          </Box>
        </Popover.Target>
        <Popover.Dropdown
          aria-label={t`Dashboard settings`}
          data-testid="dashboard-settings-menu"
        >
          <MenuSteps
            dashboard={dashboard}
            onClearCache={() => {
              setIsOpen(false);
              confirmClearCache();
            }}
          />
        </Popover.Dropdown>
      </Popover>
      {confirmationModal}
    </>
  );
}

function useClearCache(dashboard?: StoreDashboard) {
  const { show, modalContent } = useConfirmation();
  const [sendToast] = useToast();
  const clearCache = useInvalidateTarget(
    typeof dashboard?.id === "number" ? dashboard.id : null,
    "dashboard",
    { shouldThrowErrors: true },
  );
  const handleConfirm = async () => {
    try {
      await clearCache();
      sendToast({ message: t`Cache cleared` });
    } catch {
      // `useInvalidateTarget` has shown what went wrong
    }
  };
  const confirmClearCache = () =>
    show({
      title: t`Clear all cached results for ${dashboard?.name}?`,
      confirmButtonText: t`Clear cache`,
      onConfirm: handleConfirm,
    });
  return { confirmClearCache, confirmationModal: modalContent };
}

/** Mounted only while the menu is open, so the menu always opens on its first step. */
function MenuSteps({
  dashboard,
  onClearCache,
}: {
  dashboard: StoreDashboard;
  onClearCache: () => void;
}) {
  const dispatch = useDispatch();
  const [isPickingPolicy, setIsPickingPolicy] = useState(false);
  const [isFullWidth, setIsFullWidth] = useFullWidth();
  const canWrite = dashboard.can_write && !dashboard.archived;
  const canSetPolicy =
    (dashboard.can_set_cache_policy ?? canWrite) &&
    PLUGIN_CACHING.isGranularCachingEnabled();
  const dashboardId = dashboard.id;

  const containerRef = useRef<HTMLDivElement>(null);
  const showPolicies = (isPicking: boolean) => {
    // the clicked button goes away with its step: without the focus the menu misses `Escape`
    containerRef.current?.focus();
    setIsPickingPolicy(isPicking);
  };

  if (isPickingPolicy && typeof dashboardId === "number") {
    return (
      <Box ref={containerRef} className={S.Steps} tabIndex={-1}>
        <CachingPolicyStep
          dashboardId={dashboardId}
          draft={dashboard.prototypeCacheStrategy}
          onBack={() => showPolicies(false)}
        />
      </Box>
    );
  }

  const handleAutoApplyChange = (isAutoApplied: boolean) => {
    dispatch(applyDraftParameterValues());
    dispatch(
      setDashboardAttributes({
        id: dashboardId,
        attributes: { auto_apply_filters: isAutoApplied },
      }),
    );
  };

  return (
    <Box ref={containerRef} className={S.Steps} tabIndex={-1}>
      <Box className={S.Section}>
        <Text className={S.SectionTitle}>{t`Settings`}</Text>
        <Switch
          className={S.Switch}
          checked={isFullWidth}
          label={t`Full-width layout`}
          onChange={(event) => setIsFullWidth(event.currentTarget.checked)}
        />
        <Switch
          className={S.Switch}
          checked={Boolean(dashboard.auto_apply_filters)}
          disabled={!canWrite}
          label={t`Auto-apply filters`}
          onChange={(event) =>
            handleAutoApplyChange(event.currentTarget.checked)
          }
        />
      </Box>
      {canSetPolicy && typeof dashboardId === "number" && (
        <>
          <Box className={S.Section}>
            <Text className={S.SectionTitle}>{t`Caching policy`}</Text>
            <CachingPolicyItem
              dashboardId={dashboardId}
              draft={dashboard.prototypeCacheStrategy}
              onClick={() => showPolicies(true)}
            />
          </Box>
          <Box className={S.Section}>
            <UnstyledButton className={S.Item} onClick={onClearCache}>
              {t`Clear cache for this dashboard`}
            </UnstyledButton>
          </Box>
        </>
      )}
    </Box>
  );
}

const DASHBOARD_MODELS: ["dashboard"] = ["dashboard"];

/** The dashboard's caching policy: the one picked in this editing session, else the saved one. */
function useCachingPolicy(dashboardId: number, draft?: CacheStrategy) {
  const { configs, isLoading, error } = useCacheConfigs({
    model: DASHBOARD_MODELS,
    id: dashboardId,
  });
  const saved = configs?.find(({ model_id }) => model_id === dashboardId);
  const strategy: CacheStrategy = draft ??
    saved?.strategy ?? { type: "inherit" };
  return { strategy, isLoading, error };
}

function CachingPolicyItem({
  dashboardId,
  draft,
  onClick,
}: {
  dashboardId: number;
  draft?: CacheStrategy;
  onClick: () => void;
}) {
  const { strategy, isLoading, error } = useCachingPolicy(dashboardId, draft);
  if (error) {
    return (
      <Text
        className={S.Message}
        c="text-secondary"
      >{t`Couldn't load the caching policy`}</Text>
    );
  }
  return (
    <UnstyledButton className={S.Item} disabled={isLoading} onClick={onClick}>
      {isLoading ? (
        <Loader size="xs" />
      ) : (
        getShortStrategyLabel(strategy, "dashboard")
      )}
      <Icon name="chevronright" className={S.ItemChevron} />
    </UnstyledButton>
  );
}

function CachingPolicyStep({
  dashboardId,
  draft,
  onBack,
}: {
  dashboardId: number;
  draft?: CacheStrategy;
  onBack: () => void;
}) {
  const dispatch = useDispatch();
  const { strategy } = useCachingPolicy(dashboardId, draft);

  const handlePick = (type: CacheStrategyType) => {
    // picking the current policy again keeps its details, such as a duration set elsewhere
    if (type !== strategy.type) {
      dispatch(
        setDashboardAttributes({
          id: dashboardId,
          attributes: { prototypeCacheStrategy: getStrategyWithDefaults(type) },
        }),
      );
    }
    onBack();
  };

  return (
    <>
      <Box className={S.Header}>
        <ActionIcon
          className={S.BackButton}
          aria-label={t`Back`}
          onClick={onBack}
        >
          <Icon name="chevronleft" size={12} />
        </ActionIcon>
        <Text className={S.HeaderTitle}>{t`Caching policy`}</Text>
      </Box>
      <Box className={S.Section} role="listbox" aria-label={t`Caching policy`}>
        {Object.entries(PLUGIN_CACHING.strategies).map(([type, option]) => {
          const description =
            option.description &&
            getLabelString(option.description, "dashboard");
          return (
            <UnstyledButton
              key={type}
              className={S.Policy}
              role="option"
              aria-selected={type === strategy.type}
              onClick={() => isValidStrategyName(type) && handlePick(type)}
            >
              <span>{getLabelString(option.label, "dashboard")}</span>
              {description && (
                <span className={S.PolicyDescription}>{description}</span>
              )}
            </UnstyledButton>
          );
        })}
      </Box>
    </>
  );
}

/**
 * PROTOTYPE: the menu has no step for a policy's details (how long, how often), so a picked
 * policy starts with the defaults of the caching settings form.
 */
function getStrategyWithDefaults(type: CacheStrategyType): CacheStrategy {
  switch (type) {
    case "duration":
      return {
        type,
        duration: 24,
        unit: CacheDurationUnit.Hours,
        refresh_automatically: false,
      };
    case "schedule":
      return { type, schedule: defaultCron, refresh_automatically: false };
    case "ttl":
      return {
        type,
        multiplier: 10,
        min_duration_ms: defaultMinDurationMs,
        min_duration_seconds: Math.ceil(defaultMinDurationMs / 1000),
      };
    case "inherit":
    case "nocache":
      return { type };
  }
}
