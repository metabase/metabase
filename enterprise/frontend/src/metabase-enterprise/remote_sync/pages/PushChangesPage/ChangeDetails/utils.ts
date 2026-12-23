import { t } from "ttag";

import type {
  IconName,
  RemoteSyncDirtyItem,
  RemoteSyncEditor,
} from "metabase-types/api";

import { getModelIcon } from "../../../utils";
import type { ChangeType } from "../change-type";
import { getEditorName } from "../utils";

export function getEditorNames(editors: RemoteSyncEditor[]): string {
  return editors.map(getEditorName).join(", ");
}

export function getRevertMessage(item: RemoteSyncDirtyItem): string {
  switch (item.sync_status) {
    case "create":
      return t`It was added after the last push, so reverting deletes it. You can't undo this.`;
    case "update":
      return t`It goes back to how it was at the last push.`;
    case "delete":
    case "removed":
      return t`It comes back as it was at the last push.`;
  }
}

/** What to say about a change that the API has no summary for. */
export function getEmptySummary(item: RemoteSyncDirtyItem): string {
  switch (item.sync_status) {
    case "create":
      return t`Added since the last push. The YAML below has the details.`;
    case "update":
      return t`Nothing visible changed. The YAML below has the details.`;
    case "delete":
    case "removed":
      return t`Removed since the last push.`;
  }
}

/** What one item of the type is called, such as "Question". */
export function getChangeTypeName(type: ChangeType): string {
  switch (type) {
    case "action":
      return t`Action`;
    case "actiontest":
      return t`Action test`;
    case "question":
      return t`Question`;
    case "model":
      return t`Model`;
    case "metric":
      return t`Metric`;
    case "cardtest":
      return t`Metric test`;
    case "collection":
      return t`Collection`;
    case "customvizplugin":
      return t`Custom visualization`;
    case "dashboard":
      return t`Dashboard`;
    case "dataapp":
      return t`Data app`;
    case "dimension":
      return t`Field remapping`;
    case "document":
      return t`Document`;
    case "fieldusersettings":
      return t`Field settings`;
    case "glossary":
      return t`Glossary term`;
    case "measure":
      return t`Measure`;
    case "measuretest":
      return t`Measure test`;
    case "nativequerysnippet":
      return t`Snippet`;
    case "pythonlibrary":
      return t`Python library`;
    case "segment":
      return t`Segment`;
    case "segmenttest":
      return t`Segment test`;
    case "tableusersettings":
      return t`Published table`;
    case "timeline":
      return t`Timeline`;
    case "transform":
      return t`Transform`;
    case "transformtag":
      return t`Transform tag`;
    case "transformtest":
      return t`Transform test`;
  }
}

/** Like the icon of the item's model, but telling questions, models and metrics apart. */
export function getChangeIcon(
  item: RemoteSyncDirtyItem,
  type: ChangeType | undefined,
): IconName {
  return type === "model" || type === "metric"
    ? type
    : getModelIcon(item.model);
}
