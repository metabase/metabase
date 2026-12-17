import { useMemo } from "react";
import { t } from "ttag";

import { useGetNativeDatasetQuery } from "metabase/api";
import { getEngineNativeType } from "metabase/databases/utils/engine";
import { useMetadataProvider } from "metabase/metadata-store";
import { getCompiledNativeQuery } from "metabase/querying/native";
import { useNavigate } from "metabase/router";
import { Button } from "metabase/ui";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import type {
  CardDisplayType,
  VisualizationSettings,
} from "metabase-types/api";

import { getNativeQuestionVizSettings } from "../native-question";

type OpenNativeQuestionButtonProps = {
  query: Lib.Query;
  display: CardDisplayType;
  vizSettings: VisualizationSettings;
};

/**
 * Opens `query`'s native form as a new question in the query builder, in the
 * same tab. Loading while the native query compiles, and hidden when it
 * can't be compiled. Only for users who can write native queries.
 */
export const OpenNativeQuestionButton = ({
  query,
  display,
  vizSettings,
}: OpenNativeQuestionButtonProps) => {
  const navigate = useNavigate();
  const metadataProvider = useMetadataProvider(Lib.databaseID(query));
  const datasetQuery = useMemo(() => Lib.toJsQuery(query), [query]);
  const { currentData: compiled, isFetching } =
    useGetNativeDatasetQuery(datasetQuery);
  const nativeQuery =
    compiled !== undefined
      ? getCompiledNativeQuery(query, compiled, metadataProvider)
      : null;
  if (!isFetching && nativeQuery === null) {
    return null;
  }

  const engine = Lib.databaseDisplayInfo(query)?.engine ?? undefined;
  const label =
    getEngineNativeType(engine) === "json"
      ? t`Open as a native question`
      : t`Open as a SQL question`;
  const handleClick = () => {
    if (nativeQuery !== null) {
      navigate(
        Urls.serializedQuestion({
          display,
          visualization_settings: getNativeQuestionVizSettings(vizSettings),
          dataset_query: Lib.toJsQuery(nativeQuery),
        }),
      );
    }
  };

  return (
    <Button variant="default" loading={isFetching} onClick={handleClick}>
      {label}
    </Button>
  );
};
