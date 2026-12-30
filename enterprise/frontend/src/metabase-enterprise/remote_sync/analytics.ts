import { trackSimpleEvent } from "metabase/analytics";
import type { DatabaseId } from "metabase-types/api";

export function trackBranchSwitched({
  triggeredFrom,
}: {
  triggeredFrom: "admin-settings" | "app-bar";
}) {
  trackSimpleEvent({
    event: "remote_sync_branch_switched",
    triggered_from: triggeredFrom,
  });
}

export function trackBranchCreated({
  triggeredFrom,
}: {
  triggeredFrom: "branch-picker" | "conflict-modal";
}) {
  trackSimpleEvent({
    event: "remote_sync_branch_created",
    triggered_from: triggeredFrom,
  });
}

export function trackPullChanges({
  triggeredFrom,
  force,
}: {
  triggeredFrom: "admin-settings" | "app-bar";
  force: boolean;
}) {
  trackSimpleEvent({
    event: "remote_sync_pull_changes",
    triggered_from: triggeredFrom,
    ...(force && { event_detail: "force" }),
  });
}

export function trackPushChanges({
  triggeredFrom,
  force,
}: {
  triggeredFrom: "app-bar" | "conflict-modal";
  force: boolean;
}) {
  trackSimpleEvent({
    event: "remote_sync_push_changes",
    triggered_from: triggeredFrom,
    ...(force && { event_detail: "force" }),
  });
}

export function trackRemoteSyncSettingsChanged({
  triggeredFrom,
}: {
  triggeredFrom: "admin-settings" | "data-studio";
}) {
  trackSimpleEvent({
    event: "remote_sync_settings_changed",
    triggered_from: triggeredFrom,
  });
}

export function trackRemoteSyncDeactivated() {
  trackSimpleEvent({
    event: "remote_sync_deactivated",
    triggered_from: "admin-settings",
  });
}

export function trackTableRemappingToggled(
  enabled: boolean,
  databaseId: DatabaseId,
) {
  trackSimpleEvent({
    event: "remote_sync_table_remapping_toggled",
    event_detail: enabled ? "on" : "off",
    target_id: databaseId,
    triggered_from: "admin-settings-databases",
  });
}
