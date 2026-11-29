import { PLUGIN_CONFORMANCE_SYNC } from "metabase/plugins";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { ClosedTableIcon } from "./components/ClosedTableIcon";
import { FieldNote } from "./components/FieldNote";
import { GroupSelectionAction } from "./components/GroupSelectionAction";
import { GroupSettings } from "./components/GroupSettings";
import { SharedFieldSetting } from "./components/SharedFieldSetting";
import { TableNote } from "./components/TableNote";
import { useGroupEntries } from "./hooks/use-group-entries";

export function initializePlugin() {
  if (hasPremiumFeature("conformance_sync")) {
    PLUGIN_CONFORMANCE_SYNC.isEnabled = true;
    PLUGIN_CONFORMANCE_SYNC.useGroupEntries = useGroupEntries;
    PLUGIN_CONFORMANCE_SYNC.GroupSettings = GroupSettings;
    PLUGIN_CONFORMANCE_SYNC.GroupSelectionAction = GroupSelectionAction;
    PLUGIN_CONFORMANCE_SYNC.ClosedTableIcon = ClosedTableIcon;
    PLUGIN_CONFORMANCE_SYNC.TableNote = TableNote;
    PLUGIN_CONFORMANCE_SYNC.FieldNote = FieldNote;
    PLUGIN_CONFORMANCE_SYNC.SharedFieldSetting = SharedFieldSetting;
  }
}
