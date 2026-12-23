import { t } from "ttag";

import type { ChangeType } from "../change-type";

function getChangeTypeLabel(type: ChangeType): string {
  switch (type) {
    case "action":
      return t`Actions`;
    case "actiontest":
      return t`Action tests`;
    case "question":
      return t`Questions`;
    case "model":
      return t`Models`;
    case "metric":
      return t`Metrics`;
    case "cardtest":
      return t`Metric tests`;
    case "collection":
      return t`Collections`;
    case "customvizplugin":
      return t`Custom visualizations`;
    case "dashboard":
      return t`Dashboards`;
    case "dataapp":
      return t`Data apps`;
    case "dimension":
      return t`Field remappings`;
    case "document":
      return t`Documents`;
    case "fieldusersettings":
      return t`Field settings`;
    case "glossary":
      return t`Glossary terms`;
    case "measure":
      return t`Measures`;
    case "measuretest":
      return t`Measure tests`;
    case "nativequerysnippet":
      return t`Snippets`;
    case "pythonlibrary":
      return t`Python libraries`;
    case "segment":
      return t`Segments`;
    case "segmenttest":
      return t`Segment tests`;
    case "tableusersettings":
      return t`Published tables`;
    case "timeline":
      return t`Timelines`;
    case "transform":
      return t`Transforms`;
    case "transformtag":
      return t`Transform tags`;
    case "transformtest":
      return t`Transform tests`;
  }
}

const SEMANTIC_LAYER_TYPES: ChangeType[] = [
  "metric",
  "tableusersettings",
  "measure",
  "segment",
  "nativequerysnippet",
  "fieldusersettings",
  "dimension",
  "glossary",
];

const COMMON_TYPES: ChangeType[] = [
  "dashboard",
  "question",
  "document",
  "collection",
  "model",
];

type FilterOption = {
  type: ChangeType;
  label: string;
};

/** The options for `types`: first the semantic layer, then other common types, then the rest by label. */
export function getFilterGroups(types: ChangeType[]): FilterOption[][] {
  const getOption = (type: ChangeType) => ({
    type,
    label: getChangeTypeLabel(type),
  });
  const isAvailable = (type: ChangeType) => types.includes(type);
  const isOther = (type: ChangeType) =>
    !SEMANTIC_LAYER_TYPES.includes(type) && !COMMON_TYPES.includes(type);

  return [
    SEMANTIC_LAYER_TYPES.filter(isAvailable).map(getOption),
    COMMON_TYPES.filter(isAvailable).map(getOption),
    types
      .filter(isOther)
      .map(getOption)
      .sort((a, b) => a.label.localeCompare(b.label)),
  ].filter((group) => group.length > 0);
}
