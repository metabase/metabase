import * as Urls from "metabase/urls";

import type { TreeItem } from "../types";

export const getTreeRowHref = (row: { original: TreeItem }): string | null => {
  const { data } = row.original;

  if (data.model === "empty-state" || data.model === "collection") {
    return null;
  }
  if (data.id == null) {
    return null;
  }

  switch (data.model) {
    case "table":
      return Urls.dataStudioTable(data.id);
    case "metric":
      return Urls.dataStudioMetric({ id: data.id, name: data.name });
    case "snippet":
      return Urls.dataStudioSnippet({ id: data.id, name: data.name });
    case "action":
      return Urls.dataStudioAction({ id: data.id, name: data.name });
    default:
      return null;
  }
};
