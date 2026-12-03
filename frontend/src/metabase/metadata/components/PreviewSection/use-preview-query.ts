import { useState } from "react";

import type * as Lib from "metabase-lib";

export function usePreviewQuery(
  key: string,
  buildQuery: () => Lib.Query | undefined,
): Lib.Query | undefined {
  const [preview, setPreview] = useState<{ key: string; query?: Lib.Query }>();
  if (preview?.key === key && preview.query) {
    return preview.query;
  }

  // Retry missing metadata, but don't refetch an existing preview on unrelated metadata updates.
  const query = buildQuery();
  if (query || preview?.key !== key) {
    setPreview({ key, query });
  }
  return query;
}
