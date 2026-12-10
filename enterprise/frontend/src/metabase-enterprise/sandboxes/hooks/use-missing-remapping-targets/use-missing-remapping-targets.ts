import { useMemo } from "react";

import { skipToken, useGetAdhocQueryMetadataQuery } from "metabase/api";
import {
  type CardMetadataOverrides,
  type MetadataSelectorOpts,
  selectQuestionFromCardBuilderWithCardOverrides,
} from "metabase/metadata-store";
import { useSelector } from "metabase/redux";
import type { AttributeRemappingsDraft } from "metabase-enterprise/sandboxes/types";
import {
  getAttributesWithoutTarget,
  hasAnyRemapping,
  unsetMissingRemappingTargets,
} from "metabase-enterprise/sandboxes/utils";
import type { UnsavedCard, UserAttributeKey } from "metabase-types/api";

// Hoisted: the metadata selector memoises on the options object.
const WITH_SENSITIVE_FIELDS: MetadataSelectorOpts = {
  includeSensitiveFields: true,
};

type MissingRemappingTargets = {
  /** Empty until the query's metadata has loaded. */
  attributes: UserAttributeKey[];
  /** `false` until the query's metadata has loaded. */
  hasEveryTarget: boolean;
};

/**
 * The attributes that `remappings` maps to a target the query of `card` lacks. The query processor ignores some of
 * those targets, which would show every row of the query. `card` is `null` while its query loads or when it cannot be shown.
 */
export function useMissingRemappingTargets(
  remappings: AttributeRemappingsDraft,
  card: UnsavedCard | null,
  cardOverrides: CardMetadataOverrides | null,
): MissingRemappingTargets {
  const hasRemapping = hasAnyRemapping(remappings);
  const request = card != null && {
    ...card.dataset_query,
    settings: { include_sensitive_fields: true },
  };
  const { currentData, error } = useGetAdhocQueryMetadataQuery(
    hasRemapping && request ? request : skipToken,
  );
  const buildQuestion = useSelector((state) =>
    selectQuestionFromCardBuilderWithCardOverrides(
      state,
      cardOverrides,
      WITH_SENSITIVE_FIELDS,
    ),
  );
  const isLoading = hasRemapping && currentData == null && error == null;

  const attributes = useMemo(
    () =>
      !hasRemapping || isLoading || card == null
        ? []
        : getAttributesWithoutTarget(
            unsetMissingRemappingTargets(remappings, buildQuestion(card)),
          ),
    [hasRemapping, isLoading, card, remappings, buildQuestion],
  );

  return { attributes, hasEveryTarget: !isLoading && attributes.length === 0 };
}
