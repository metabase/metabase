import { skipToken, useTranslateSandboxQueryQuery } from "metabase/api";
import type { CardMetadataOverrides } from "metabase/metadata-store";
import type { CardId, DatasetQuery } from "metabase-types/api";

type ShownSandboxQuery = {
  /** `query` as the admin sees it, or `undefined` while it loads. */
  query: DatasetQuery | undefined;
  /**
   * The metadata of the snapshots `snapshotIds`, each under its original's id. While a change of the arguments
   * loads, the metadata for the previous ones.
   */
  cards: CardMetadataOverrides | null;
  error: unknown;
};

/**
 * `query`, which reads the snapshots `snapshotIds` by their own ids, as the admin sees it: each snapshot under the id
 * of its original. Without snapshots, `query` is shown as it is.
 */
export function useShownSandboxQuery(
  query: DatasetQuery | null,
  snapshotIds: CardId[],
): ShownSandboxQuery {
  const hasSnapshots = query != null && snapshotIds.length > 0;
  const { data, currentData, error } = useTranslateSandboxQueryQuery(
    hasSnapshots
      ? { query, snapshot_ids: snapshotIds, to: "originals" }
      : skipToken,
  );

  return {
    query: hasSnapshots ? currentData?.query : (query ?? undefined),
    cards: hasSnapshots ? (data?.cards ?? null) : null,
    error,
  };
}
