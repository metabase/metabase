import { useDisclosure } from "@mantine/hooks";
import { useCallback, useEffect, useRef, useState } from "react";
import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import { EmptyState } from "metabase/common/components/EmptyState";
import type { ToastArgs } from "metabase/common/hooks";
import { useIsSmallScreen } from "metabase/common/hooks/use-is-small-screen";
import { getUserIsAdmin } from "metabase/current-user";
import { useDispatch, useSelector } from "metabase/redux";
import { addUndo } from "metabase/redux/undo";
import { useSearchParams } from "metabase/router";
import { useSetting } from "metabase/settings";
import {
  Box,
  Button,
  Group,
  Icon,
  Loader,
  Stack,
  Text,
  Title,
} from "metabase/ui";

import { trackAdvisoriesPageViewed } from "../../analytics";
import { useSyncSecurityAdvisoriesMutation } from "../../api";
import { AdvisoryFilterBar } from "../AdvisoryFilterBar/AdvisoryFilterBar";
import { AdvisoryList } from "../AdvisoryList/AdvisoryList";
import { NotificationChannelConfigModal } from "../NotificationChannelConfigModal/NotificationChannelConfigModal";
import { NotificationConfigBanner } from "../NotificationConfigBanner/NotificationConfigBanner";
import { UpgradeBanner } from "../UpgradeBanner/UpgradeBanner";
import {
  NotificationConfigProvider,
  useNotificationConfigState,
} from "../hooks/use-notification-config";
import { useSecurityAdvisories } from "../hooks/use-security-advisories";
import type { AdvisoryFilter } from "../types";
import { filterAdvisories, getTargetUpgradeVersion } from "../utils";

import S from "./AdvisoriesPage.module.css";

const DEFAULT_FILTER: AdvisoryFilter = {
  severity: "all",
  showAcknowledged: false,
};

const SYNC_TIMEOUT_MS = 60_000;
const SYNC_TOAST_ID = "security-center-sync";

export function AdvisoriesPage() {
  const [searchParams] = useSearchParams();
  const [isPolling, setIsPolling] = useState(false);
  const {
    data: advisories,
    lastCheckedAt,
    lastSyncAttemptedAt,
    lastSyncError,
    isError,
    acknowledgeAdvisory,
    acknowledgeAdvisories,
  } = useSecurityAdvisories(isPolling);
  const [syncAdvisories, { isLoading: isSyncing }] =
    useSyncSecurityAdvisoriesMutation();
  const [filter, setFilter] = useState<AdvisoryFilter>(DEFAULT_FILTER);
  const [settingsOpen, { open: openSettings, close: closeSettings }] =
    useDisclosure(searchParams.get("open") === "notifications");
  const isAdmin = useSelector(getUserIsAdmin);
  const version = useSetting("version");
  const dispatch = useDispatch();
  const sendSyncToast = useCallback(
    (toast: ToastArgs) => dispatch(addUndo({ ...toast, id: SYNC_TOAST_ID })),
    [dispatch],
  );
  const isSmallScreen = useIsSmallScreen();

  const lastSyncAttemptedAtBeforeSync = useRef<string | null>(null);

  const handleSync = useCallback(async () => {
    lastSyncAttemptedAtBeforeSync.current = lastSyncAttemptedAt;
    sendSyncToast({
      icon: "sync",
      message: t`Checking for security advisories…`,
      timeout: 0,
    });

    try {
      await syncAdvisories().unwrap();
      setIsPolling(true);
    } catch {
      sendSyncToast({
        variant: "negative",
        message: t`Failed to check for security advisories`,
      });
    }
  }, [lastSyncAttemptedAt, syncAdvisories, sendSyncToast]);

  useEffect(() => {
    if (!isPolling) {
      return;
    }

    const syncCompleted =
      lastSyncAttemptedAt !== null &&
      lastSyncAttemptedAt !== lastSyncAttemptedAtBeforeSync.current;

    if (syncCompleted && lastSyncError !== null) {
      setIsPolling(false);
      sendSyncToast({
        variant: "negative",
        message: t`Couldn't check for security advisories. Advisories may be out of date.`,
      });
    } else if (syncCompleted) {
      setIsPolling(false);
      sendSyncToast({
        icon: "check_filled",
        message: t`Security advisories are up to date`,
      });
    }
  }, [isPolling, lastSyncAttemptedAt, lastSyncError, sendSyncToast]);

  useEffect(() => {
    if (!isPolling) {
      return;
    }

    const timeoutId = setTimeout(() => {
      setIsPolling(false);
      sendSyncToast({
        variant: "warning",
        message: t`Security advisory check is taking longer than expected. Results will appear when ready.`,
      });
    }, SYNC_TIMEOUT_MS);

    return () => clearTimeout(timeoutId);
  }, [isPolling, sendSyncToast]);

  const isSyncInProgress = isSyncing || isPolling;

  useEffect(() => {
    trackAdvisoriesPageViewed();
  }, []);

  const currentVersion = version?.tag ?? "";
  const targetVersion = getTargetUpgradeVersion(advisories);
  const filtered = filterAdvisories(advisories, filter);

  if (isError) {
    return (
      <Box className={S.root}>
        <Stack gap="xl" className={S.header}>
          <Title order={1}>{t`Security advisories`}</Title>
        </Stack>
        <Stack gap="xxl" className={S.content}>
          <EmptyState
            className={S.emptyState}
            icon="warning_triangle_filled"
            message={t`Something went wrong loading security advisories.`}
          />
        </Stack>
      </Box>
    );
  }

  return (
    <Box className={S.root} data-testid="advisories-page">
      <Stack gap="lg" className={S.header}>
        <Group gap="sm" align="center">
          <Title order={1}>{t`Security advisories`}</Title>
          <Box style={{ flex: 1 }} />
          {isAdmin && (
            <>
              <Button
                variant="subtle"
                leftSection={
                  isSyncInProgress ? (
                    <Loader size="1rem" />
                  ) : (
                    <Icon name="sync" />
                  )
                }
                onClick={handleSync}
                disabled={isSyncInProgress}
                data-testid="sync-advisories"
              >
                {isSmallScreen ? null : t`Check now`}
              </Button>
              <Button
                variant="subtle"
                leftSection={<Icon name="gear" />}
                onClick={() => openSettings()}
                data-testid="notification-config-toggle"
              >
                {isSmallScreen ? null : t`Notification settings`}
              </Button>
            </>
          )}
        </Group>
        <Text c="text-secondary" data-testid="current-version">
          {t`Current version`}: {currentVersion}
          {version?.date ? (
            <>
              {" ("}
              {t`released`} <DateTime value={version.date} unit="day" />
              {")"}
            </>
          ) : null}
        </Text>
        <Stack gap="xs">
          <Text c="text-secondary" data-testid="last-checked-at">
            {t`Last successful check`}:{" "}
            {lastCheckedAt ? (
              <DateTime value={lastCheckedAt} unit="minute" />
            ) : (
              t`Never`
            )}
          </Text>
          {lastSyncError !== null && (
            <Text c="feedback-negative" data-testid="last-sync-error">
              {t`The last check for security advisories failed. Advisories may be out of date.`}
            </Text>
          )}
        </Stack>
        <UpgradeBanner targetVersion={targetVersion} />
        {isAdmin && (
          <NotificationConfigBanner onConfigureClick={openSettings} />
        )}
      </Stack>
      <Stack gap="xxl" className={S.content}>
        {advisories.length > 0 && (
          <AdvisoryFilterBar
            className={S.filterBar}
            filter={filter}
            onChange={setFilter}
          />
        )}
        <AdvisoryList
          className={S.list}
          advisories={filtered}
          onAcknowledge={isAdmin ? acknowledgeAdvisory : undefined}
          onAcknowledgeAll={isAdmin ? acknowledgeAdvisories : undefined}
        />
      </Stack>
      {isAdmin && (
        <NotificationSettings opened={settingsOpen} onClose={closeSettings} />
      )}
    </Box>
  );
}

type NotificationSettingsProps = {
  opened: boolean;
  onClose: () => void;
};

/** Admin-only: holds the notification config so its requests run only for admins. */
function NotificationSettings({ opened, onClose }: NotificationSettingsProps) {
  const notificationConfig = useNotificationConfigState();

  return (
    <NotificationConfigProvider value={notificationConfig}>
      <NotificationChannelConfigModal opened={opened} onClose={onClose} />
    </NotificationConfigProvider>
  );
}
