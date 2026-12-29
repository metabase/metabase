import cx from "classnames";
import { inflect } from "inflection";
import { useMemo } from "react";
import { P, match } from "ts-pattern";
import { t } from "ttag";

import {
  skipToken,
  useGetAdhocQueryQuery,
  useGetTableQueryMetadataQuery,
} from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { getRequiredFilterMessage } from "metabase/querying/required-filter";
import { useStore } from "metabase/redux";
import { Loader, Stack, Text, Tooltip, rem } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { ForeignKey } from "metabase-types/api";

import S from "./Relationship.module.css";
import {
  getForeignKeyCountQuery,
  getForeignKeyQuery,
  getForeignKeyQuestionUrl,
} from "./utils";

interface Props {
  fk: ForeignKey;
  rowId: string | number;
  onClick?: () => void;
}

export const Relationship = ({ fk, rowId, onClick }: Props) => {
  // Read at build time rather than subscribed: the query feeds an ad-hoc
  // request, and rebuilding it on every metadata change would refetch.
  const store = useStore();
  // Lib needs the required field of a related Table that has a rule. Tables with no rule send no request.
  const relatedTableId = fk.origin?.table_id;
  const hasRequiredFilter = fk.origin?.table?.required_filter_field_id != null;
  const { data: relatedTable, isLoading: isRelatedTableLoading } =
    useGetTableQueryMetadataQuery(
      hasRequiredFilter && relatedTableId != null
        ? { id: relatedTableId }
        : skipToken,
    );
  const fkQueryWithDefault = useMemo(
    () =>
      isRelatedTableLoading
        ? undefined
        : getForeignKeyQuery(store.getState(), fk, rowId),
    // relatedTable is not read above, but loading it changes the metadata the query is built from
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [store, fk, rowId, isRelatedTableLoading, relatedTable],
  );
  const fkQuery =
    fkQueryWithDefault?.type === "query" ? fkQueryWithDefault.query : undefined;
  const fkCountQuery = useMemo(
    () => (fkQuery != null ? getForeignKeyCountQuery(fkQuery) : undefined),
    [fkQuery],
  );
  const fkQuestionUrl = useMemo(
    () =>
      fkQuery != null
        ? getForeignKeyQuestionUrl(store.getState(), fkQuery)
        : undefined,
    [store, fkQuery],
  );

  const {
    data: dataset,
    error,
    isFetching,
  } = useGetAdhocQueryQuery(
    fkCountQuery != null ? Lib.toJsQuery(fkCountQuery) : skipToken,
  );

  const count = useMemo(() => {
    if (!dataset) {
      return undefined;
    }

    return dataset.data.rows[0]?.[0] ?? 0; // rows array can be empty (metabase#62156)
  }, [dataset]);
  const clickable = typeof count === "number" && count > 0;
  const originTableName = fk.origin?.table?.display_name ?? "";
  const relationName =
    typeof count === "number"
      ? inflect(originTableName, count)
      : originTableName;
  const tooltip = match(fkQueryWithDefault)
    .with({ type: "needs-value" }, ({ query, violation }) =>
      getRequiredFilterMessage(query, violation),
    )
    .with(
      { type: "query", defaultFilterName: P.string },
      ({ defaultFilterName }) =>
        t`Counts rows where ${defaultFilterName}, the default filter for this table.`,
    )
    .otherwise(() => null);

  return (
    <Stack
      className={cx({
        [S.clickable]: clickable,
      })}
      gap={rem(12)}
      {...(clickable
        ? { component: Link, to: fkQuestionUrl, onClick }
        : undefined)}
    >
      {(isFetching || isRelatedTableLoading) && <Loader size="md" />}

      {!isFetching && !isRelatedTableLoading && (
        <Tooltip label={tooltip} disabled={tooltip == null}>
          <Text
            c={count === 0 ? "text-disabled" : "text-secondary"}
            className={S.text}
            fw="bold"
            fz={rem(24)}
            lh={1}
          >
            {error || fkQueryWithDefault?.type === "needs-value"
              ? t`Unknown`
              : String(count)}
          </Text>
        </Tooltip>
      )}

      <Text
        c={count === 0 ? "text-disabled" : "text-secondary"}
        className={S.text}
        fw="bold"
        lh={1}
      >
        {relationName}
      </Text>
    </Stack>
  );
};
